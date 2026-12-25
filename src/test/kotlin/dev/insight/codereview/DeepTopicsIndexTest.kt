package dev.insight.codereview

import dev.insight.model.CodeFile
import dev.insight.model.RadarSymbolKind
import dev.insight.model.RadarSymbols
import dev.insight.review.OutlineDeclaration
import dev.insight.review.SourceOutline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsIndexTest {
    private val absolute = "/project/src/Auth.kt"

    private fun units(
        text: String,
        vararg decls: OutlineDeclaration,
    ) = extractDeepTopicUnitsFromOutline("src/Auth.kt", absolute, text, SourceOutline(decls.toList()))

    private val original = "fun login() {\n  check()\n}\nfun logout() {\n  clear()\n}"

    private fun originalUnits() = units(original, outlineDeclaration("login", 1..3), outlineDeclaration("logout", 4..6))

    private class Disk {
        val saved = HashMap<String, DeepTopicFileEntries>()
        var writes = 0

        fun core() =
            DeepTopicsIndexCore(load = { saved[it] }, save = { path, value ->
                writes++
                if (value == null) saved.remove(path) else saved[path] = value
            })
    }

    @Test
    fun `a bounded index evicts least recently used files and loads them again`() {
        val disk = Disk()
        var loads = 0
        val core =
            DeepTopicsIndexCore(
                load = {
                    loads++
                    disk.saved[it]
                },
                save = { path, value -> if (value == null) disk.saved.remove(path) else disk.saved[path] = value },
                maxFiles = 1,
            )
        val other = "/project/src/Other.kt"
        val (login) = originalUnits()
        val (otherLogin) =
            extractDeepTopicUnitsFromOutline("src/Other.kt", other, original, SourceOutline(listOf(outlineDeclaration("login", 1..3))))
        core.put(login, "Auth > Login", null)
        core.put(otherLogin, "Other > Login", null)

        val before = loads
        assertEquals(
            "Other > Login",
            core
                .entries(other)
                ?.entries
                ?.single()
                ?.topic,
        )
        assertEquals("a recent file is served from memory", before, loads)
        assertEquals(
            "Auth > Login",
            core
                .entries(absolute)
                ?.entries
                ?.single()
                ?.topic,
        )
        assertEquals("an evicted file is loaded again", before + 1, loads)
    }

    @Test
    fun `saved topics restore for unchanged atoms and survive a new index`() {
        val disk = Disk()
        val core = disk.core()
        val (login, logout) = originalUnits()
        core.put(login, "Auth > Session > Login", "Starts a session")
        core.put(logout, "Auth > Session > Logout", "Ends a session")

        val reopened = Disk().apply { saved.putAll(disk.saved) }.core()
        val restored = reopened.restore(originalUnits())
        assertEquals("Auth > Session > Login", restored[login.path]?.topic)
        assertEquals("Starts a session", restored[login.path]?.reason)
        assertEquals("Ends a session", restored[logout.path]?.reason)
    }

    @Test
    fun `edited atoms match their entry as stale and moved atoms stay fresh`() {
        val core = Disk().core()
        originalUnits().forEach { core.put(it, "Auth > ${it.qualifiedName}", null) }
        val edited = "// header\nfun login() {\n  check()\n}\nfun logout() {\n  clearAll()\n}"
        val current = units(edited, outlineDeclaration("login", 2..4), outlineDeclaration("logout", 5..7))

        val matches = matchDeepTopics(current, core.entries(absolute)!!.entries).associateBy { it.unit.qualifiedName }
        assertFalse(matches.getValue("login").stale)
        assertTrue(matches.getValue("logout").stale)
        assertEquals(setOf(current[0].path), core.restore(current).keys)

        val lenses = deepTopicLenses(current, core.entries(absolute)!!.entries)
        assertEquals(listOf(2, 5), lenses.map { it.line })
        assertEquals("Auth › logout (outdated)", lenses[1].text)
    }

    @Test
    fun `reclassifying replaces the stale entry and remove forgets the file`() {
        val disk = Disk()
        val core = disk.core()
        originalUnits().forEach { core.put(it, "Auth > Old", "old reason") }
        val edited =
            units(
                "fun login() {\n  check(1)\n}\nfun logout() {\n  clear()\n}",
                outlineDeclaration("login", 1..3),
                outlineDeclaration("logout", 4..6),
            )
        core.put(edited[0], "Auth > New", null)

        val entries = core.entries(absolute)!!.entries
        assertEquals(2, entries.size)
        assertEquals(listOf("Auth > New", "Auth > Old"), entries.map { it.topic })
        assertNull("a new topic does not keep the old reason", entries[0].reason)

        val writes = disk.writes
        core.put(edited[1], "Auth > Old", "old reason")
        assertEquals("an unchanged entry is not saved again", writes, disk.writes)

        core.remove(edited)
        assertNull(core.entries(absolute))
        assertNull(disk.saved[absolute])
    }

    @Test
    fun `classifying one overload keeps the other overload entry`() {
        val disk = Disk()
        val core = disk.core()
        val text = "fun parse(a: Int) {\n  one()\n}\nfun parse(b: String) {\n  two()\n}"
        val overloads = units(text, outlineDeclaration("parse", 1..3), outlineDeclaration("parse", 4..6))
        // The second overload has no entry yet; it must not take the first one's as stale.
        core.put(overloads[0], "Parsing > 1", null, overloads)
        core.put(overloads[1], "Parsing > 4", null, overloads)
        assertEquals(2, core.entries(absolute)!!.entries.size)

        val edited =
            units(
                "fun parse(a: Int) {\n  one()\n}\nfun parse(b: String) {\n  three()\n}",
                outlineDeclaration("parse", 1..3),
                outlineDeclaration("parse", 4..6),
            )
        core.put(edited[1], "Parsing > Text", null, edited)

        val entries = core.entries(absolute)!!.entries
        assertEquals(listOf("Parsing > 1", "Parsing > Text"), entries.map { it.topic })
        assertEquals(setOf(edited[0].path, edited[1].path), core.restore(edited).keys)

        core.remove(listOf(edited[1])) { edited }
        assertEquals(listOf("Parsing > 1"), core.entries(absolute)!!.entries.map { it.topic })
    }

    @Test
    fun `reclassifying a file drops entries for removed declarations`() {
        val core = Disk().core()
        originalUnits().forEach { core.put(it, "Auth > ${it.qualifiedName}", null) }
        val current = units("fun login() {\n  check(1)\n}", outlineDeclaration("login", 1..3))
        core.put(current.single(), "Auth > Updated login", null, current, pruneMissing = true)

        assertEquals(listOf("login"), core.entries(absolute)!!.entries.map { it.qualifiedName })
        assertEquals(listOf("login"), matchDeepTopics(originalUnits(), core.entries(absolute)!!.entries).map { it.unit.qualifiedName })
    }

    @Test
    fun `whole file clear drops entries outside the current outline`() {
        val disk = Disk()
        val core = disk.core()
        originalUnits().forEach { core.put(it, "Auth > ${it.qualifiedName}", null) }

        assertEquals(setOf(absolute), core.remove(emptyList(), wholeFiles = setOf(absolute)))
        assertNull(core.entries(absolute))
        assertNull(disk.saved[absolute])
    }

    @Test
    fun `an answer queued before cache clear cannot restore cleared entries`() {
        val disk = Disk()
        val core = disk.core()
        val unit = originalUnits().first()
        val generation = core.generation
        core.put(unit, "Auth > Login", null)
        synchronized(core) {
            disk.saved.clear()
            core.forget()
        }

        val changed =
            core.mutate(generation) {
                core.put(unit, "Auth > Old answer", null)
                setOf(absolute)
            }
        assertTrue(changed.isEmpty())
        assertNull(core.entries(absolute))
    }

    @Test
    fun `entries round trip through json and skip damaged items`() {
        val value =
            DeepTopicFileEntries(
                "src/Auth.kt",
                listOf(
                    DeepTopicEntry("Auth.login", "FUNCTION", "h1", "Auth > Login", "why", 3),
                    DeepTopicEntry("Auth.logout", null, "h2", "Auth > Logout"),
                ),
            )
        assertEquals(value, deepTopicEntriesFromJson(deepTopicEntriesToJson(value)))

        val damaged =
            deepTopicEntriesToJson(value).asJsonObject.apply {
                getAsJsonArray("entries").add(
                    com.google.gson
                        .JsonObject()
                        .apply { addProperty("name", "x") },
                )
            }
        assertEquals(2, deepTopicEntriesFromJson(damaged)!!.entries.size)
        assertNull(deepTopicEntriesFromJson(com.google.gson.JsonPrimitive("bad")))
    }

    @Test
    fun `targeted gaps survive saving a member and reopening the whole file with adjacent uncovered code`() {
        val file =
            CodeFile(
                "src/Auth.kt",
                absolute,
                "val before = 1\nclass Auth {\n  val flag = true\n  fun login() {}\n  val limit = 2\n}\nval after = 3",
            )
        val auth =
            OutlineDeclaration(
                RadarSymbolKind.CLASS,
                "Auth",
                2..6,
                bytes = 80,
                symbols = RadarSymbols(mapOf(RadarSymbolKind.CLASS to 1)),
                children = listOf(outlineDeclaration("login", 4..4)),
            )
        val extraction = deepTopicExtraction(file, SourceOutline(listOf(auth)), auth.lines, auth.name)
        val all = extraction.fileUnits.getValue(absolute)
        assertEquals(listOf(1..1, 2..3, 4..4, 5..5, 7..7), all.map { it.lines })
        val disk = Disk()
        val core = disk.core()
        val gaps = extraction.units.filter { it.isGap }
        assertEquals(listOf(2..3, 5..5), gaps.map { it.lines })
        for (gap in gaps) core.put(gap, "Auth > Settings", null, all, pruneMissing = true)
        core.put(extraction.units.single { !it.isGap }, "Auth > Login", null, all, pruneMissing = true)

        val restored = disk.core().restore(all)
        for (gap in gaps) assertEquals("Auth > Settings", restored[gap.path]?.topic)
    }

    @Test
    fun `identical gaps in different classes keep separate topics`() {
        val text = "class A {\nfun run() {}\nval flag = true\n}\nclass B {\nfun run() {}\nval flag = true\n}"

        fun container(
            name: String,
            start: Int,
        ) = OutlineDeclaration(
            RadarSymbolKind.CLASS,
            name,
            start..start + 3,
            bytes = 40,
            symbols = RadarSymbols(),
            children = listOf(outlineDeclaration("run", start + 1..start + 1)),
        )
        val all = units(text, container("A", 1), container("B", 5))
        val (first, second) = all.filter { it.isGap }
        val core = Disk().core()
        core.put(first, "Flags > First", null, all, pruneMissing = true)
        core.put(second, "Flags > Second", null, all, pruneMissing = true)
        assertEquals("Flags > First", core.restore(listOf(first))[first.path]?.topic)
        assertEquals("Flags > Second", core.restore(listOf(second))[second.path]?.topic)
    }

    @Test
    fun `unknown gap units persist, stay fresh across line shifts, mark stale on edits, and prune when resolved`() {
        val core = Disk().core()
        val withGap = units("val topFlag = true\nfun login() {\n  check()\n}", outlineDeclaration("login", 2..4))
        val gap = withGap.single { it.isGap }
        core.put(gap, "Auth > Flags", "Defines top-level flag.", withGap, pruneMissing = true)

        val savedEntry = core.entries(absolute)!!.entries.single()
        assertEquals(UNKNOWN_GAP_KIND, savedEntry.kind)

        val shifted = units("\n\nval topFlag = true\nfun login() {\n  check()\n}", outlineDeclaration("login", 4..6))
        val shiftedGap = shifted.single { it.isGap }
        val restored = core.restore(shifted)
        assertEquals("Auth > Flags", restored[shiftedGap.path]?.topic)
        assertEquals("Defines top-level flag.", restored[shiftedGap.path]?.reason)

        val edited = units("val topFlag = false\nfun login() {\n  check()\n}", outlineDeclaration("login", 2..4))
        assertTrue(core.restore(edited).isEmpty())
        val staleMatch = matchDeepTopics(edited, core.entries(absolute)!!.entries).single { it.unit.isGap }
        assertTrue(staleMatch.stale)

        val resolved = units("fun login() {\n  check()\n}", outlineDeclaration("login", 1..3))
        core.put(resolved.single(), "Auth > Login", null, resolved, pruneMissing = true)
        assertEquals(listOf("FUNCTION"), core.entries(absolute)!!.entries.map { it.kind })
    }
}
