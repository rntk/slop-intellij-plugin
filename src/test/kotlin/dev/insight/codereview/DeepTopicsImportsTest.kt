package dev.insight.codereview

import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.SourceOutline
import dev.insight.review.reviewFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsImportsTest {
    private val text =
        listOf(
            "package dev.example",
            "",
            "import com.google.gson.Gson",
            "import dev.example.store.Storage",
            "// grouped below",
            "import kotlinx.coroutines.launch",
            "",
            "class Service {",
            "    fun run() {}",
            "}",
        ).joinToString("\n")
    private val file = CodeFile("src/Service.kt", "/p/src/Service.kt", text)
    private val storage = DeepTopicImportTarget("/p/src/store/Storage.kt", "Storage")

    private fun import(
        path: String,
        line: Int,
        target: DeepTopicImportTarget? = null,
    ) = DeepTopicImport(path, line..line, target)

    private fun labelsOf(
        lines: List<String>,
        occupied: List<IntRange>,
    ): List<String> {
        val source = CodeFile("src/A.kt", "/p/src/A.kt", lines.joinToString("\n"))
        val imports =
            lines
                .withIndex()
                .filter {
                    it.value.startsWith(
                        "import ",
                    )
                }.map { import(deepTopicImportPath(it.value), it.index + 1) }
        val units = deepTopicImportUnits(source, imports, occupied)
        val derived = deriveImportTopics(units, emptyList(), emptyMap(), emptyMap())
        return units.map { derived.getValue(it.path).label }
    }

    @Test
    fun `import paths drop keywords, aliases, wildcards and quotes`() {
        assertEquals("com.example.Storage", deepTopicImportPath("import com.example.Storage as Store"))
        assertEquals("java.util.List", deepTopicImportPath("import static java.util.List;"))
        assertEquals("java.util", deepTopicImportPath("import java.util.*"))
        assertEquals("fmt", deepTopicImportPath("f \"fmt\""))
        assertEquals("a.b.c", deepTopicImportPath("from a.b import c, d"))
        assertEquals("std::collections", deepTopicImportPath("use std::collections::{HashMap, HashSet};"))
        assertEquals("./store", deepTopicImportPath("import { Storage } from './store'"))
    }

    @Test
    fun `each import line outside declarations is its own atom`() {
        val imports =
            listOf(
                import("com.google.gson.Gson", 3),
                import("dev.example.store.Storage", 4),
                import("kotlinx.coroutines.launch", 6),
                import("a.b.C", 9),
            )
        val units = deepTopicImportUnits(file, imports, occupied = listOf(8..10))
        assertEquals(listOf(3..3, 4..4, 6..6), units.map { it.lines })
        assertTrue(units.all { it.symbolKind == RadarSymbolKind.IMPORT })
        assertEquals("src/Service.kt#imports:3", units.first().path)
        assertEquals("com.google.gson.Gson", units.first().qualifiedName)
        val shared = deepTopicImportUnits(file, listOf(import("a.b.C", 3), import("a.b.D", 3)), occupied = emptyList())
        assertEquals(2, shared.single().imports.size)
    }

    @Test
    fun `import names are the path or the common prefix of several`() {
        assertEquals("com.google.gson.Gson", deepTopicImportName(listOf("com.google.gson.Gson", "com.google.gson.Gson")))
        assertEquals("com.google.gson.*", deepTopicImportName(listOf("com.google.gson.Gson", "com.google.gson.JsonObject")))
        assertEquals("std::collections::*", deepTopicImportName(listOf("std::collections::HashMap", "std::collections::HashSet")))
        assertEquals("net/*", deepTopicImportName(listOf("net/http", "net/url")))
        assertEquals("fmt and 1 more", deepTopicImportName(listOf("fmt", "os")))
    }

    @Test
    fun `similar neighbours share their prefix and different ones keep full names`() {
        val lines =
            listOf(
                "import com.intellij.openapi.diagnostic.ControlFlowException",
                "import com.intellij.openapi.diagnostic.logger",
                "import com.intellij.openapi.fileTypes.FileType",
                "import com.intellij.psi.PsiElement",
                "import com.intellij.psi.PsiFile",
                "",
                "// local",
                "import com.intellij.psi.util.PsiTreeUtil",
                "import kotlinx.coroutines.CancellationException",
                "fun main() {}",
                "import com.intellij.psi.PsiManager",
            )
        assertEquals(
            listOf(
                "Imports > com.intellij.openapi.*",
                "Imports > com.intellij.openapi.*",
                "Imports > com.intellij.openapi.*",
                "Imports > com.intellij.psi.*",
                "Imports > com.intellij.psi.*",
                "Imports > com.intellij.psi.*",
                "Imports > kotlinx.coroutines.CancellationException",
                "Imports > com.intellij.psi.PsiManager",
            ),
            labelsOf(lines, occupied = listOf(10..10)),
        )
    }

    @Test
    fun `short paths group only when their packages match`() {
        assertEquals(
            listOf("Imports > java.util.*", "Imports > java.util.*", "Imports > java.io.File"),
            labelsOf(listOf("import java.util.List", "import java.util.Map", "import java.io.File"), occupied = emptyList()),
        )
    }

    @Test
    fun `lines of a grouped import statement do not separate its imports`() {
        val lines = listOf("import (", "    \"net/http\"", "", "    \"net/url\"", ")", "func main() {}")
        val source = CodeFile("main.go", "/p/main.go", lines.joinToString("\n"))
        val imports = listOf(DeepTopicImport("net/http", 2..2, statement = 1..5), DeepTopicImport("net/url", 4..4, statement = 1..5))
        val units = deepTopicImportUnits(source, imports, occupied = listOf(6..6))
        assertEquals(listOf(units), deepTopicImportGroups(units))
        assertEquals(
            setOf("Imports > net/*"),
            deriveImportTopics(units, emptyList(), emptyMap(), emptyMap()).values.mapTo(HashSet()) { it.label },
        )
    }

    @Test
    fun `the topic of a target comes from its members, else from its file`() {
        val entries =
            listOf(
                "Storage.read" to "Persistence > Reads",
                "Storage.write" to "Persistence > Writes",
                "Storage.close" to "Persistence > Reads",
                "Other" to "Tools > Misc",
                "Other.x" to "Tools > Misc",
                "Other.y" to "Tools > Misc",
            )
        assertEquals("Persistence > Reads", deepTopicOfTarget(storage, entries))
        assertEquals("Tools > Misc", deepTopicOfTarget(DeepTopicImportTarget("/p", "Missing"), entries))
        assertEquals(null, deepTopicOfTarget(storage, emptyList()))
    }

    @Test
    fun `reasons name the topics of imported project code`() {
        val units = deepTopicImportUnits(file, listOf(import("dev.example.store.Storage", 4, storage)), occupied = emptyList())
        val derived = deriveImportGroupTopics(units) { if (it == storage) "Persistence > Storage" else null }.values.single()
        assertEquals("Imports > dev.example.store.Storage", derived.label)
        assertTrue(derived.reason, derived.reason.contains("dev.example.store.Storage → Persistence > Storage"))
    }

    @Test
    fun `derived reasons read shown labels first and saved entries for other files`() {
        val outline =
            SourceOutline(
                listOf(
                    OutlineDeclaration(
                        RadarSymbolKind.CLASS,
                        "Service",
                        8..10,
                        30,
                        RadarSymbols(mapOf(RadarSymbolKind.CLASS to 1)),
                        children =
                            listOf(
                                OutlineDeclaration(
                                    RadarSymbolKind.FUNCTION,
                                    "run",
                                    9..9,
                                    10,
                                    RadarSymbols(mapOf(RadarSymbolKind.FUNCTION to 1)),
                                ),
                            ),
                    ),
                ),
            )
        val self = DeepTopicImportTarget(file.absolutePath, "Service")
        val imports = listOf(import("dev.example.Service", 3, self), import("dev.example.store.Storage", 4, storage))
        val extraction = deepTopicExtraction(file, outline, targetLines = null, targetName = null, imports = imports)
        val (serviceImport, storageImport) = extraction.imports
        val run = extraction.units.single()

        val unlabeled =
            deriveImportTopics(
                extraction.imports,
                extraction.units,
                emptyMap(),
                mapOf(
                    storage.absolutePath to listOf("Storage.read" to "Persistence > Reads"),
                ),
            )
        assertEquals("Imports > dev.example.Service", unlabeled.getValue(serviceImport.path).label)
        assertEquals("Imports > dev.example.store.Storage", unlabeled.getValue(storageImport.path).label)
        assertTrue(unlabeled.getValue(storageImport.path).reason.contains("→ Persistence > Reads"))

        val labeled = deriveImportTopics(extraction.imports, extraction.units, mapOf(run.path to "Service > Running"), emptyMap())
        assertTrue(labeled.getValue(serviceImport.path).reason.contains("→ Service > Running"))
    }

    @Test
    fun `targeted extraction and files without outlines get no import blocks`() {
        val imports = listOf(import("a.b.C", 3))
        assertTrue(deepTopicExtraction(file, null, null, null, imports).imports.isEmpty())
        assertTrue(deepTopicExtraction(file, SourceOutline.EMPTY, 8..10, "Service", imports).imports.isEmpty())
        // Without declarations, one fallback atom covers the whole file, imports included.
        assertTrue(deepTopicExtraction(file, SourceOutline.EMPTY, null, null, imports).imports.isEmpty())
        val outline =
            SourceOutline(
                listOf(
                    OutlineDeclaration(
                        RadarSymbolKind.FUNCTION,
                        "run",
                        9..9,
                        10,
                        RadarSymbols(
                            mapOf(
                                RadarSymbolKind.FUNCTION to 1,
                            ),
                        ),
                    ),
                ),
            )
        assertEquals(1, deepTopicExtraction(file, outline, null, null, imports).imports.size)
    }

    @Test
    fun `grouping and deriving import topics do not read a deferred file again`() {
        val sample =
            listOf(
                "package dev.example",
                "",
                "import com.google.gson.Gson",
                "// still the same group",
                "import com.google.gson.JsonObject",
                "val separator = 1",
                "import com.google.gson.JsonArray",
            ).joinToString("\n")
        var diskText = sample
        var reads = 0
        val deferred =
            CodeFile.deferred(
                path = "src/Deferred.kt",
                absolutePath = "/p/src/Deferred.kt",
                fingerprint = reviewFingerprint("code", "src/Deferred.kt", sample),
                chunks = emptyList(),
                stamp = 1L,
                length = sample.length.toLong(),
                fileTypeName = "Kotlin",
                lineCount = 7,
                textLength = sample.length,
                utf8Size = sample.length,
                store = null,
            ) {
                reads++
                diskText
            }
        val imports =
            listOf(
                import("com.google.gson.Gson", 3),
                import("com.google.gson.JsonObject", 5),
                import("com.google.gson.JsonArray", 7),
            )
        val units = deepTopicImportUnits(deferred, imports, occupied = emptyList())
        assertEquals(1, reads)

        // Evict and invalidate the file on disk: any further read would throw IllegalStateException.
        deferred.dropText()
        diskText += "\n// modified"
        reads = 0

        val groups = deepTopicImportGroups(units)
        assertEquals(listOf(units.take(2), units.drop(2)), groups)
        val derived = deriveImportTopics(units, emptyList(), emptyMap(), emptyMap())
        assertEquals(
            listOf("Imports > com.google.gson.*", "Imports > com.google.gson.*", "Imports > com.google.gson.JsonArray"),
            units.map { derived.getValue(it.path).label },
        )
        assertEquals(0, reads)
    }
}
