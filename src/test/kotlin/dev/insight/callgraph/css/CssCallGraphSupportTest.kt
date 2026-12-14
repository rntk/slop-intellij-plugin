package dev.insight.callgraph.css

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.callgraph.ProjectGraphAnalyzer
import dev.insight.codereview.codeStructure
import dev.insight.graph.RelationKind
import dev.insight.review.RadarSymbolKind
import dev.insight.review.SourceStructure

class CssCallGraphSupportTest : BasePlatformTestCase() {
    private val source =
        """
        @import "base.css";

        @property --gap {
          syntax: '<length>';
          inherits: false;
          initial-value: 4px;
        }

        :root {
          --accent: #c00;
        }

        @keyframes pulse {
          from { opacity: 0; }
          to { opacity: 1; }
        }

        .button {
          color: var(--accent);
          animation-name: pulse;
        }
        """.trimIndent() + "\n"

    fun testOutlineListsRulesKeyframesAndCustomProperties() {
        val structure =
            ReadAction.compute<SourceStructure?, Throwable> {
                codeStructure(project, "app.css", FileTypeManager.getInstance().getFileTypeByFileName("app.css"), source)
            } ?: error("No CSS support")

        assertEquals(1, structure.symbols[RadarSymbolKind.IMPORT])
        assertEquals(2, structure.symbols[RadarSymbolKind.PROPERTY])
        assertEquals(listOf(1..1), structure.outline.importRanges)
        val top = structure.outline.declarations
        assertEquals(
            listOf(RadarSymbolKind.PROPERTY, RadarSymbolKind.OTHER, RadarSymbolKind.OTHER, RadarSymbolKind.OTHER),
            top.map { it.kind },
        )
        assertEquals(listOf("--accent"), top[1].children.map { it.name })
        assertEquals(".button", top[3].name)
    }

    fun testRelationsLinkImportsCustomPropertiesAndKeyframes() {
        myFixture.addFileToProject("base.css", "body { margin: 0; }\n")
        val file = myFixture.addFileToProject("app.css", source)
        val relations =
            ReadAction.compute<List<Triple<String, String, RelationKind>>, Throwable> {
                buildList {
                    ProjectGraphAnalyzer.relations(file) { from, to, kind -> add(Triple(label(from), label(to), kind)) }
                }
            }

        assertTrue(relations.toString(), Triple("app.css", "base.css", RelationKind.IMPORT) in relations)
        assertTrue(relations.toString(), Triple(".button", "--accent", RelationKind.REFERENCE) in relations)
        assertTrue(relations.toString(), Triple(".button", "pulse", RelationKind.REFERENCE) in relations)
        assertTrue(relations.toString(), Triple(":root", "--accent", RelationKind.CONTAINS) in relations)
    }

    private fun label(element: PsiElement): String =
        when (element) {
            is PsiFile -> element.name
            is PsiNamedElement -> element.name ?: element.text
            else -> element.text.substringBefore("{").trim()
        }
}
