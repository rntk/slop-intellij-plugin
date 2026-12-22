package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.serviceContainer.AlreadyDisposedException
import dev.insight.agent.TextSpill
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** The project's [CodeTextStore] in the IDE's temporary folder; its files are deleted when the project closes. */
@Service(Service.Level.PROJECT)
internal class CodeTextSpill : Disposable {
    val store = CodeTextStore(Path.of(PathManager.getTempPath(), "insight-code-text"))

    override fun dispose() = store.close()

    companion object {
        fun store(project: Project): CodeTextStore = project.service<CodeTextSpill>().store
    }
}

/** Spills captured texts to [project]'s store, which is opened on first use. */
internal fun projectTextSpill(project: Project): TextSpill =
    spill@{ text, fingerprint ->
        if (project.isDisposed) return@spill null
        val store =
            try {
                CodeTextSpill.store(project)
            } catch (_: AlreadyDisposedException) {
                return@spill null
            }
        store.spill(text, fingerprint)
    }

/**
 * Compresses [text] into this store, or onto the heap when the store cannot write it, and returns how to read it back.
 * Null for a text with an unpaired surrogate, which would not survive the UTF-8 round trip.
 */
internal fun CodeTextStore.spill(
    text: String,
    fingerprint: String,
): (() -> String)? {
    val bytes =
        try {
            text.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return null
        }
    val compressed = ByteArrayOutputStream().also { output -> DeflaterOutputStream(output).use { it.write(bytes) } }.toByteArray()
    val blob = put(fingerprint, compressed) ?: return { inflate(compressed) }
    return { inflate(read(blob)) }
}

private fun inflate(compressed: ByteArray): String =
    InflaterInputStream(compressed.inputStream()).use { it.readAllBytes() }.decodeToString(throwOnInvalidSequence = true)
