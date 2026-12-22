package dev.insight.review.constructs

import com.intellij.openapi.project.Project
import dev.insight.codereview.codeFile
import dev.insight.testing.runBlockingWithTimeout

internal fun scanConstructs(
    project: Project,
    path: String,
    text: String,
): FileConstructs =
    runBlockingWithTimeout {
        ConstructAnalyzer(project).analyze(listOf(codeFile(path, text))).files.single()
    }

/** The start line and label of every range of [kind]. */
internal fun List<ConstructRange>.startsAndLabels(kind: ConstructKind): List<Pair<Int, String>> =
    filter { it.kind == kind }.map { it.startLine to it.label }
