package dev.insight.canvas

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import dev.insight.agent.ChatRole
import dev.insight.storage.InsightPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

private val LOG = logger<CanvasSessionStore>()

/** A saved session as listed for the reader to pick one, without its cards. */
data class CanvasSessionEntry(
    val id: String,
    val rootPath: String,
    val title: String,
    val updated: Long,
    val cards: Int,
)

/**
 * Canvas sessions saved as one JSON file each in [directory]. Every call does file IO, so call it off the EDT. A
 * damaged, unreadable or newer-version file is skipped and logged; a failed write is logged. Nothing throws to callers.
 */
class CanvasSessionStore
    @JvmOverloads
    constructor(
        internal val directory: Path,
        private val legacyDirectory: Path? = null,
    ) {
        @Volatile private var migrated = legacyDirectory == null

        /**
         * Listed entries by file, with the attributes they were read at. A save replaces the file, which changes its key,
         * time or size, so a refresh of the sessions list reads only the files that changed. Damaged files stay cached too,
         * so they are not read and logged again on every refresh.
         */
        private val entries = ConcurrentHashMap<Path, Pair<FileStamp, CanvasSessionEntry?>>()

        /**
         * Cached JSON encoding of each card instance of the most recently saved session, keyed by identity so unchanged
         * immutable cards are reused verbatim across autosaves without re-serializing their text, chats, or base64 images.
         * Only one session is kept: autosaves come from the session being edited, and keeping more would pin the cards
         * (and a second copy of their text) of sessions that were switched away from or closed.
         */
        private val encodedCards =
            object : LinkedHashMap<String, IdentityHashMap<CanvasCard, String>>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IdentityHashMap<CanvasCard, String>>): Boolean =
                    size > MAX_CACHED_SESSIONS
            }

        /** Number of times a card was serialized to JSON (not served from [encodedCards]); for tests. */
        internal var cardEncodeCount: Int = 0
            private set

        private data class FileStamp(
            val key: Any?,
            val modified: Long,
            val size: Long,
        )

        private fun migrateLegacyIfNeeded() {
            if (migrated) return
            synchronized(this) {
                if (migrated) return
                migrated = true
                val legacy = legacyDirectory ?: return
                if (legacy == directory || Files.exists(directory) || !Files.isDirectory(legacy)) return
                runCatching {
                    val files = legacy.listDirectoryEntries("*$SUFFIX").filter { it.isRegularFile() }
                    if (files.isEmpty()) return
                    Files.createDirectories(directory)
                    for (source in files) {
                        val target = directory.resolve(source.fileName)
                        if (!Files.exists(target)) {
                            runCatching { Files.copy(source, target) }
                                .onFailure {
                                    rethrowCancellation(it)
                                    if (it !is FileAlreadyExistsException) LOG.warn("Could not migrate canvas session $source", it)
                                }
                        }
                    }
                }.onFailure {
                    rethrowCancellation(it)
                    LOG.warn("Could not migrate canvas sessions from $legacy", it)
                }
            }
        }

        /** Saved sessions, newest first; only those of [rootPath] when it is set. */
        fun list(rootPath: String? = null): List<CanvasSessionEntry> {
            migrateLegacyIfNeeded()
            val files =
                runCatching { if (Files.isDirectory(directory)) directory.listDirectoryEntries("*$SUFFIX") else emptyList() }
                    .onFailure {
                        rethrowCancellation(it)
                        LOG.warn("Could not list canvas sessions in $directory", it)
                    }.getOrDefault(emptyList())
            val listed =
                files.mapNotNull { file ->
                    val attributes =
                        runCatching { Files.readAttributes(file, BasicFileAttributes::class.java) }
                            .onFailure(::rethrowCancellation)
                            .getOrNull()
                            ?.takeIf { it.isRegularFile } ?: return@mapNotNull null
                    val stamp = FileStamp(attributes.fileKey(), attributes.lastModifiedTime().toMillis(), attributes.size())
                    val cached = entries[file]?.takeIf { it.first == stamp }
                    file to (cached ?: (stamp to readEntry(file)).also { entries[file] = it }).second
                }
            entries.keys.retainAll(listed.mapTo(HashSet()) { it.first })
            return listed
                .mapNotNull { it.second }
                .filter { rootPath == null || it.rootPath == rootPath }
                .sortedWith(compareByDescending<CanvasSessionEntry> { it.updated }.thenBy { it.id })
        }

        /** The saved session [id], or null when it is missing or unreadable. */
        fun load(id: String): CanvasSession? {
            migrateLegacyIfNeeded()
            return file(id)?.let(::read)?.let(::decode)
        }

        /** Saves [session] atomically, replacing an earlier save; returns whether it was written. */
        fun save(session: CanvasSession): Boolean =
            synchronized(this) {
                migrateLegacyIfNeeded()
                val file = file(session.id) ?: return false
                val previousCards = encodedCards[session.id]
                val nextCards = IdentityHashMap<CanvasCard, String>(session.cards.size)
                runCatching {
                    Files.createDirectories(directory)
                    val temp = Files.createTempFile(directory, "canvas-", ".tmp")
                    try {
                        Files.newBufferedWriter(temp, StandardCharsets.UTF_8).use { out ->
                            json.newJsonWriter(out).use { writer ->
                                writeSession(writer, session, previousCards, nextCards)
                            }
                        }
                        try {
                            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } catch (e: AtomicMoveNotSupportedException) {
                            LOG.debug("Atomic move not supported; falling back to a plain move", e)
                            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
                        }
                        encodedCards[session.id] = nextCards
                    } finally {
                        Files.deleteIfExists(temp)
                    }
                }.onFailure {
                    rethrowCancellation(it)
                    LOG.warn("Could not save canvas session ${session.id}", it)
                }.isSuccess
            }

        enum class DeleteResult { DELETED, NOT_FOUND, FAILED }

        /** Deletes the saved session [id], distinguishing an already-absent file from a failure. */
        fun delete(id: String): DeleteResult =
            synchronized(this) {
                migrateLegacyIfNeeded()
                encodedCards.remove(id)
                val file = file(id) ?: return DeleteResult.FAILED
                runCatching { if (Files.deleteIfExists(file)) DeleteResult.DELETED else DeleteResult.NOT_FOUND }
                    .onFailure {
                        rethrowCancellation(it)
                        LOG.warn("Could not delete canvas session $id", it)
                    }.getOrDefault(DeleteResult.FAILED)
            }

        /** Ids are generated by [newCanvasId]; anything else could name a file outside the directory. */
        internal fun file(id: String): Path? =
            if (ID.matches(id)) {
                directory.resolve("$id$SUFFIX")
            } else {
                LOG.warn("Ignoring canvas session with invalid id '$id'")
                null
            }

        private fun read(file: Path): JsonObject? =
            runCatching {
                val root = JsonParser.parseString(Files.readString(file)).asJsonObject
                val version = root["version"]?.asInt
                if (version == null || version !in 1..VERSION) {
                    LOG.info("Skipping canvas session $file of version $version")
                    null
                } else {
                    root.getAsJsonObject("session")
                }
            }.onFailure {
                rethrowCancellation(it)
                if (it is NoSuchFileException) {
                    LOG.debug(
                        "No canvas session at $file",
                    )
                } else {
                    LOG.warn("Could not read canvas session $file", it)
                }
            }.getOrNull()

        /**
         * The list entry of [file], streamed so card text, chats and images are skipped rather than parsed and decoded.
         * Applies the same rules as [decode]: the session needs a valid id and a root path, and the count leaves out the
         * root, cards of unknown kind, orphans, and symbol cards without a symbol.
         */
        private fun readEntry(file: Path): CanvasSessionEntry? =
            runCatching {
                Files.newBufferedReader(file, StandardCharsets.UTF_8).use { input ->
                    val reader = JsonReader(input)
                    var version: Int? = null
                    var header: CanvasSessionEntry? = null
                    var hasSession = false
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "version" -> version = reader.nullableInt()
                            "session" -> {
                                hasSession = true
                                header = readEntryHeader(reader)
                            }
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    if (version == null || version !in 1..VERSION) {
                        LOG.info("Skipping canvas session $file of version $version")
                        null
                    } else {
                        if (hasSession && header == null) LOG.warn("Could not decode canvas session $file")
                        header
                    }
                }
            }.onFailure {
                rethrowCancellation(it)
                if (it is NoSuchFileException) {
                    LOG.debug("No canvas session at $file")
                } else {
                    LOG.warn("Could not read canvas session $file", it)
                }
            }.getOrNull()

        private fun readEntryHeader(reader: JsonReader): CanvasSessionEntry? {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                return null
            }
            var id: String? = null
            var rootPath: String? = null
            var title: String? = null
            var created: Long? = null
            var updated: Long? = null
            var cards = 0
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "id" -> id = reader.nullableString()
                    "rootPath" -> rootPath = reader.nullableString()
                    "title" -> title = reader.nullableString()
                    "created" -> created = reader.nullableLong()
                    "updated" -> updated = reader.nullableLong()
                    "cards" -> cards = countCards(reader)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (id == null || !ID.matches(id) || rootPath == null) return null
            val createdAt = created ?: 0L
            return CanvasSessionEntry(id, rootPath, title ?: rootPath.substringAfterLast('/'), updated ?: createdAt, cards)
        }

        /** Counts the cards [decode] keeps apart from the root, reading only their ids, kinds, parents and symbols. */
        private fun countCards(reader: JsonReader): Int {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                return 0
            }
            val kept = hashSetOf(CANVAS_ROOT)
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                var id: String? = null
                var parentId: String? = null
                var kind: String? = null
                var hasSymbol = false
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "id" -> id = reader.nullableString()
                        "parentId" -> parentId = reader.nullableString()
                        "kind" -> kind = reader.nullableString()
                        "symbol" -> hasSymbol = readHasSymbol(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                val cardId = id?.takeIf { it != CANVAS_ROOT } ?: continue
                val cardKind = enumOrNull<CardKind>(kind)?.takeIf { it != CardKind.ROOT } ?: continue
                if ((parentId ?: CANVAS_ROOT) !in kept) continue
                if (cardKind == CardKind.SYMBOL && !hasSymbol) continue
                kept += cardId
            }
            reader.endArray()
            return kept.size - 1
        }

        /** Whether the symbol at [reader] has the file path and name that [decodeSymbol] needs. */
        private fun readHasSymbol(reader: JsonReader): Boolean {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                return false
            }
            var filePath = false
            var name = false
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "filePath" -> filePath = reader.nullableString() != null
                    "name" -> name = reader.nullableString() != null
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            return filePath && name
        }

        private fun JsonReader.nullableString(): String? =
            if (peek() == JsonToken.NULL) {
                nextNull()
                null
            } else {
                nextString()
            }

        private fun JsonReader.nullableLong(): Long? =
            if (peek() == JsonToken.NULL) {
                nextNull()
                null
            } else {
                nextLong()
            }

        private fun JsonReader.nullableInt(): Int? =
            if (peek() == JsonToken.NULL) {
                nextNull()
                null
            } else {
                nextInt()
            }

        private fun encodeCard(card: CanvasCard): String {
            cardEncodeCount++
            return json.toJson(
                StoredCard(
                    card.id,
                    card.parentId,
                    card.kind.name,
                    card.anchor.startOffset,
                    card.anchor.endOffset,
                    card.anchor.line,
                    card.symbol?.let { StoredSymbol(it.filePath, it.name, it.kind, it.container, it.offset, it.line) },
                    // The root's source is read from its file each time; it keeps no snapshot.
                    card.filePath,
                    card.firstLine,
                    card.text.takeIf { card.kind != CardKind.ROOT },
                    card.textTruncated,
                    card.summary,
                    card.summaryError,
                    card.folded.map { it.name }.sorted(),
                    null,
                    null,
                    card.wholeFile,
                    encodeChats(card.chats),
                    card.activeChatId,
                    card.openedBy.name,
                    card.attachment,
                    encodeGaps(card.gapSummaries),
                    card.usages?.let { usages ->
                        StoredUsages(usages.targetName, usages.sites.map { StoredSite(it.line, it.call, it.owner) })
                    },
                    card.size?.width,
                    card.size?.height,
                ),
            )
        }

        private fun writeSession(
            writer: JsonWriter,
            session: CanvasSession,
            previousCards: IdentityHashMap<CanvasCard, String>?,
            nextCards: IdentityHashMap<CanvasCard, String>,
        ) {
            writer.beginObject()
            writer.name("version").value(VERSION)
            writer.name("session")
            writer.beginObject()
            writer.name("id").value(session.id)
            writer.name("rootPath").value(session.rootPath)
            writer.name("title").value(session.title)
            writer.name("created").value(session.created)
            writer.name("updated").value(session.updated)
            writer.name("cards")
            writer.beginArray()
            for (card in session.cards) {
                val encoded = previousCards?.get(card) ?: encodeCard(card)
                // A large picture would be held twice (base64 in the card, and again in its JSON), and kept alive for
                // every recently saved session, closed ones included. Rewriting it is a plain copy of the same bytes the
                // save writes anyway, so it is not worth caching.
                if ((card.attachment?.imageBase64?.length ?: 0) <= MAX_CACHED_IMAGE_CHARS) nextCards[card] = encoded
                writer.jsonValue(encoded)
            }
            writer.endArray()
            writer.name("zoom").value(session.view.zoom)
            writer.name("x").value(session.view.x)
            writer.name("y").value(session.view.y)
            if (session.directoryInitialized) {
                writer.name("directoryInitialized").value(true)
                session.directoryCursor?.let { writer.name("directoryCursor").value(it) }
            }
            encodePendingFiles(session.pendingFiles)?.let { pending ->
                writer.name("pendingFiles")
                writer.beginArray()
                for (item in pending) {
                    json.toJson(item, StoredPendingFile::class.java, writer)
                }
                writer.endArray()
            }
            session.assistant
                .takeIf { it.messages.isNotEmpty() || it.draft.isNotEmpty() }
                ?.let { assistant ->
                    writer.name("assistant")
                    json.toJson(encodeChats(listOf(assistant)).single(), StoredChat::class.java, writer)
                }
            writer.endObject()
            writer.endObject()
        }

        private fun encodePendingFiles(files: List<CanvasPendingFile>) =
            files
                .map {
                    StoredPendingFile(
                        it.filePath,
                        it.parentPath,
                        it.offset.takeIf { o -> o != 0 },
                        it.line.takeIf { l -> l > 0 },
                    )
                }.ifEmpty { null }

        private fun decodePendingFiles(files: List<StoredPendingFile?>?): List<CanvasPendingFile> =
            files
                .orEmpty()
                .mapNotNull { entry ->
                    val path = entry?.filePath?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    CanvasPendingFile(
                        path,
                        entry.parentPath?.takeIf { it.isNotBlank() },
                        (entry.offset ?: 0).coerceAtLeast(0),
                        (entry.line ?: 0).coerceAtLeast(0),
                    )
                }.distinctBy { it.filePath }

        private fun encodeGaps(gaps: List<GapSummary>) = gaps.map { StoredGap(it.first, it.last, it.hash, it.text) }.ifEmpty { null }

        private fun decodeGaps(gaps: List<StoredGap?>?): List<GapSummary> =
            gaps
                .orEmpty()
                .mapNotNull { gap ->
                    val first = gap?.first ?: return@mapNotNull null
                    val last = gap.last?.takeIf { it >= first } ?: return@mapNotNull null
                    GapSummary(
                        first,
                        last,
                        gap.hash ?: return@mapNotNull null,
                        gap.text?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                    )
                }.sortedBy { it.first }

        private fun decodeUsages(usages: StoredUsages?): CardUsages? {
            val name = usages?.targetName?.takeIf { it.isNotBlank() } ?: return null
            val sites =
                usages.sites.orEmpty().mapNotNull { site ->
                    CardUsageSite(site?.line?.takeIf { it >= 0 } ?: return@mapNotNull null, site.call ?: false, site.owner.orEmpty())
                }
            return CardUsages(name, sites).takeIf { sites.isNotEmpty() }
        }

        private fun encodeChats(chats: List<CanvasChat>) =
            chats.map { StoredChat(it.id, it.title, it.messages.map { m -> StoredMessage(m.role.name, m.text, m.model) }, it.draft) }

        /**
         * Lenient: missing optional fields take their defaults, unknown enum names are dropped, and a card whose parent is
         * missing is dropped. Sessions saved before the root was a card (version 1) kept the root's chats and summary apart,
         * and their cards opened from the root had no parent; they become the root card and its children.
         */
        private fun decode(stored: JsonObject): CanvasSession? =
            runCatching {
                val session = json.fromJson(stored, StoredSession::class.java)
                val id = session.id?.takeIf { ID.matches(it) } ?: error("Session without a valid id")
                val rootPath = session.rootPath ?: error("Session $id without a root path")
                val directory = session.directoryInitialized == true
                val storedRoot = session.cards.orEmpty().firstOrNull { it?.id == CANVAS_ROOT && it.kind == CardKind.ROOT.name }
                val cards = mutableListOf(decodeRoot(rootPath, directory, storedRoot, session.root))
                for (card in session.cards.orEmpty()) {
                    val cardId = card?.id?.takeIf { it != CANVAS_ROOT } ?: continue
                    val kind = enumOrNull<CardKind>(card.kind)?.takeIf { it != CardKind.ROOT } ?: continue
                    val parentId = card.parentId ?: CANVAS_ROOT
                    // Parents are saved before their children; an orphan has nowhere to be drawn.
                    if (cards.none { it.id == parentId }) continue
                    val symbol = decodeSymbol(card.symbol)
                    if (kind == CardKind.SYMBOL && symbol == null) continue
                    val chats =
                        decodeChats(card.chats).ifEmpty {
                            listOf(CanvasChat(messages = decodeMessages(card.messages), draft = card.draft.orEmpty()))
                        }
                    cards +=
                        CanvasCard(
                            cardId,
                            parentId,
                            kind,
                            CardAnchor(card.start ?: 0, card.end ?: 0, card.line ?: 0),
                            symbol,
                            card.filePath.orEmpty(),
                            card.firstLine ?: 0,
                            card.text.orEmpty(),
                            card.truncated ?: false,
                            card.summary,
                            card.summaryError,
                            decodeFolded(card.folded),
                            chats,
                            activeChat(chats, card.activeChatId),
                            card.wholeFile ?: false,
                            enumOrNull<CardOpenedBy>(card.openedBy) ?: CardOpenedBy.USER,
                            card.attachment,
                            decodeGaps(card.gapSummaries),
                            decodeUsages(card.usages),
                            decodeSize(card),
                        )
                }
                val created = session.created ?: 0L
                CanvasSession(
                    id,
                    rootPath,
                    session.title ?: rootPath.substringAfterLast('/'),
                    created,
                    session.updated ?: created,
                    cards,
                    CanvasView(session.zoom ?: 1.0, session.x ?: 0, session.y ?: 0),
                    directory,
                    session.directoryCursor?.takeIf { directory && it.isNotBlank() },
                    decodePendingFiles(session.pendingFiles),
                    decodeChats(listOf(session.assistant)).firstOrNull() ?: CANVAS_ASSISTANT_CHAT,
                )
            }.onFailure {
                rethrowCancellation(it)
                LOG.warn("Could not decode canvas session", it)
            }.getOrNull()

        /**
         * The root card, from its saved [card], or else from the separate [legacy] root state of a version 1 session;
         * sessions saved before the root had chats start with one empty chat.
         */
        private fun decodeRoot(
            rootPath: String,
            directoryInitialized: Boolean,
            card: StoredCard?,
            legacy: StoredRoot?,
        ): CanvasCard {
            val directory = directoryInitialized || card?.symbol?.kind == "DIRECTORY"
            val chats = decodeChats(card?.chats ?: legacy?.chats).ifEmpty { listOf(CanvasChat()) }
            val base = canvasRootCard(rootPath, directory)
            val rootLine = card?.symbol?.line?.takeIf { it > 0 }
            return base.copy(
                symbol = if (rootLine != null) base.symbol?.copy(line = rootLine) else base.symbol,
                chats = chats,
                activeChatId = activeChat(chats, card?.activeChatId ?: legacy?.activeChatId),
                folded = decodeFolded(card?.folded ?: legacy?.folded),
                summary = card?.summary ?: legacy?.summary,
                summaryError = card?.summaryError ?: legacy?.summaryError,
                gapSummaries = decodeGaps(card?.gapSummaries ?: legacy?.gapSummaries),
                size = card?.let(::decodeSize),
            )
        }

        /** A card's saved size; cards saved before they could be resized have none. */
        private fun decodeSize(card: StoredCard): CardSize? = CardSize(card.width, card.height).bounded()

        private fun decodeSymbol(symbol: StoredSymbol?): SymbolRef? =
            symbol?.let {
                SymbolRef(
                    it.filePath ?: return null,
                    it.name ?: return null,
                    it.kind.orEmpty(),
                    it.container.orEmpty(),
                    it.offset ?: -1,
                    it.line ?: -1,
                )
            }

        private fun decodeFolded(folded: List<String?>?): Set<CardSection> =
            folded.orEmpty().mapNotNullTo(linkedSetOf()) {
                enumOrNull<CardSection>(it)
            }

        private fun activeChat(
            chats: List<CanvasChat>,
            id: String?,
        ): String = id?.takeIf { active -> chats.any { it.id == active } } ?: chats.first().id

        private fun decodeChats(chats: List<StoredChat?>?): List<CanvasChat> =
            chats
                .orEmpty()
                .filterNotNull()
                .mapNotNull { chat ->
                    val chatId = chat.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    CanvasChat(chatId, chat.title ?: "Chat", decodeMessages(chat.messages), chat.draft.orEmpty())
                }.distinctBy { it.id }

        private fun decodeMessages(messages: List<StoredMessage?>?): List<SavedMessage> =
            messages.orEmpty().mapNotNull { message ->
                SavedMessage(
                    enumOrNull<ChatRole>(message?.role) ?: return@mapNotNull null,
                    message?.text ?: return@mapNotNull null,
                    message?.model?.takeIf { it.isNotBlank() },
                )
            }

        // The stored shape, apart from the domain types so they can change without breaking saved files. Gson leaves
        // missing fields null, whatever Kotlin declares, so every field is nullable.
        private class StoredSession(
            val id: String?,
            val rootPath: String?,
            val title: String?,
            val created: Long?,
            val updated: Long?,
            val cards: List<StoredCard?>?,
            val zoom: Double?,
            val x: Int?,
            val y: Int?,
            val root: StoredRoot?,
            val directoryInitialized: Boolean?,
            val directoryCursor: String? = null,
            val pendingFiles: List<StoredPendingFile?>? = null,
            /** The board assistant's chat; absent in files saved before it existed, or while it is empty. */
            val assistant: StoredChat? = null,
        )

        private class StoredPendingFile(
            val filePath: String?,
            val parentPath: String?,
            val offset: Int?,
            val line: Int? = null,
        )

        /** The root state of version 1 sessions, read only to migrate them. */
        private class StoredRoot(
            val chats: List<StoredChat?>?,
            val activeChatId: String?,
            val folded: List<String?>?,
            val summary: String?,
            val summaryError: String?,
            val gapSummaries: List<StoredGap?>?,
        )

        private class StoredCard(
            val id: String?,
            val parentId: String?,
            val kind: String?,
            val start: Int?,
            val end: Int?,
            val line: Int?,
            val symbol: StoredSymbol?,
            val filePath: String?,
            val firstLine: Int?,
            val text: String?,
            val truncated: Boolean?,
            val summary: String?,
            val summaryError: String?,
            val folded: List<String?>?,
            val messages: List<StoredMessage?>?,
            val draft: String?,
            val wholeFile: Boolean?,
            val chats: List<StoredChat?>?,
            val activeChatId: String?,
            val openedBy: String?,
            val attachment: CanvasAttachment?,
            val gapSummaries: List<StoredGap?>?,
            val usages: StoredUsages?,
            val width: Int?,
            val height: Int?,
        )

        private class StoredUsages(
            val targetName: String?,
            val sites: List<StoredSite?>?,
        )

        private class StoredSite(
            val line: Int?,
            val call: Boolean?,
            val owner: String?,
        )

        private class StoredGap(
            val first: Int?,
            val last: Int?,
            val hash: Int?,
            val text: String?,
        )

        private class StoredChat(
            val id: String?,
            val title: String?,
            val messages: List<StoredMessage?>?,
            val draft: String?,
        )

        private class StoredSymbol(
            val filePath: String?,
            val name: String?,
            val kind: String?,
            val container: String?,
            val offset: Int?,
            val line: Int?,
        )

        private class StoredMessage(
            val role: String?,
            val text: String?,
            val model: String? = null,
        )

        companion object {
            /**
             * Bump when the stored shape changes incompatibly; newer files are then skipped rather than misread, and older
             * ones migrated on load. 2: the root is the first card, where version 1 kept a separate root state.
             * Optional fields added since (such as the assistant chat) need no bump: files without them still load.
             */
            private const val VERSION = 2
            private const val MAX_CACHED_SESSIONS = 1

            /** Cards with a larger base64 image are re-encoded on each save instead of cached; see [writeSession]. */
            internal const val MAX_CACHED_IMAGE_CHARS = 64 * 1024
            private const val SUFFIX = ".json"
            private val ID = Regex("[A-Za-z0-9_-]{1,64}")
            private val json = GsonBuilder().disableHtmlEscaping().create()

            /** Subdirectory under the IDE's per-project insight system path (and formerly under `.insight`). */
            const val DIRECTORY = InsightPaths.CANVAS_SESSIONS

            /** The store of [project], stored in the IDE system directory with one-time migration from legacy `.insight`. */
            fun forProject(project: Project): CanvasSessionStore? =
                CanvasSessionStore(
                    InsightPaths.canvasSessionsDir(InsightPaths.systemDir(), project.locationHash),
                    legacyDirectory = project.basePath?.let { InsightPaths.legacyCanvasSessionsDir(Path.of(it)) },
                )

            private inline fun <reified E : Enum<E>> enumOrNull(name: String?): E? = enumValues<E>().firstOrNull { it.name == name }
        }
    }

/**
 * Saves the latest requested state of a session at most once per [delayMs] (or [deferredDelayMs] for low-priority
 * changes such as drafts, panning, and streaming messages), so dragging, scrolling and typing do not write on every
 * change. [request] may be called from any thread (normally the EDT, after each model change); saves run in [scope]
 * on [context]. Call [flush] when the view closes so the last change is not lost.
 */
class CanvasSessionAutosave(
    private val store: CanvasSessionStore,
    private val scope: CoroutineScope,
    private val delayMs: Long = 1_000,
    private val context: CoroutineContext = Dispatchers.IO,
    /** The write, replaceable in tests to block or observe it. */
    private val saver: (CanvasSession) -> Boolean = store::save,
    /** The debounce wait, replaceable in tests to avoid real-time delays. */
    private val debounce: (suspend () -> Unit)? = null,
    private val deferredDelayMs: Long = 10_000,
    /** Delay-aware debounce wait, replaceable in tests to observe or control the chosen delay. */
    private val debounceFor: (suspend (Long) -> Unit)? = null,
) {
    private val pending = AtomicReference<CanvasSession?>(null)
    private val lock = Any()
    private var job: Job? = null
    private var nextDelayMs: Long = delayMs
    private var waitingDeferred: Boolean = false

    private val wait: suspend (Long) -> Unit = { ms ->
        when {
            debounceFor != null -> debounceFor(ms)
            debounce != null -> debounce()
            else -> delay(ms)
        }
    }

    /** Orders writes: the session taken from [pending] last is always written last. */
    private val writing = Any()

    /** Schedules saving [session]; a later request before the save replaces it. */
    fun request(
        session: CanvasSession,
        deferred: Boolean = false,
    ) {
        val requestedDelay = if (deferred) deferredDelayMs else delayMs
        pending.set(session)
        synchronized(lock) {
            if (job?.isActive == true) {
                if (!deferred && waitingDeferred) {
                    job?.cancel()
                    waitingDeferred = false
                    nextDelayMs = delayMs
                    startWorker()
                } else {
                    nextDelayMs = minOf(nextDelayMs, requestedDelay)
                }
                return
            }
            nextDelayMs = requestedDelay
            startWorker()
        }
    }

    /**
     * Publishes a new worker as [job] before it runs, so its identity check in [drain] holds even when [context]
     * runs it immediately (such as [Dispatchers.Unconfined]); called under [lock].
     */
    private fun startWorker() {
        val worker = scope.launch(context, start = CoroutineStart.LAZY) { drain() }
        job = worker
        worker.start()
    }

    /**
     * The scheduled worker: writes the pending state after the debounce delay, and retires only when, under [lock]
     * (which [request] also takes after setting [pending]), nothing new is pending. A request that arrived during a
     * write is therefore written by another round here instead of being left behind. A worker that was cancelled or
     * replaced by [flush], [flushAsync] or a higher-priority [request] leaves without touching [job].
     */
    private suspend fun drain() {
        val self = currentCoroutineContext()[Job]
        while (true) {
            val delayToUse =
                synchronized(lock) {
                    if (job !== self) return
                    nextDelayMs.also {
                        nextDelayMs = Long.MAX_VALUE
                        waitingDeferred = it > delayMs
                    }
                }
            wait(delayToUse)
            synchronized(lock) {
                if (job === self) waitingDeferred = false
            }
            write()
            synchronized(lock) {
                if (job !== self) return
                if (pending.get() == null) {
                    job = null
                    return
                }
            }
        }
    }

    /** True while a requested state has not been written yet. */
    val dirty: Boolean get() = pending.get() != null

    /** Writes a pending state now, on the calling thread; must be called off the EDT. */
    fun flush() {
        synchronized(lock) {
            job?.cancel()
            job = null
            waitingDeferred = false
        }
        write()
    }

    /**
     * Cancels any delayed save and writes a pending state asynchronously on [targetScope] (in [context]), so the EDT
     * can flush when closing without blocking on file IO or an in-flight write. Returns the launched job, or null
     * when nothing was pending.
     */
    fun flushAsync(targetScope: CoroutineScope): Job? =
        synchronized(lock) {
            job?.cancel()
            job = null
            waitingDeferred = false
            if (pending.get() == null) return@synchronized null
            val flusher =
                targetScope.launch(context, start = CoroutineStart.LAZY) {
                    write()
                    // A request during the write saw this job active and started no worker, so its state is scheduled here.
                    val self = currentCoroutineContext()[Job]
                    synchronized(lock) {
                        if (job !== self) return@launch
                        job = null
                        if (pending.get() != null) {
                            if (nextDelayMs == Long.MAX_VALUE) nextDelayMs = delayMs
                            startWorker()
                        }
                    }
                }
            job = flusher
            flusher.start()
            flusher
        }

    /** Waits for a scheduled save, for tests. */
    internal suspend fun join() {
        synchronized(lock) { job }?.join()
    }

    private fun write() =
        synchronized(writing) {
            pending.getAndSet(null)?.let(saver)
        }
}

private fun rethrowCancellation(e: Throwable) {
    if (e is CancellationException || e is ProcessCanceledException) throw e
}
