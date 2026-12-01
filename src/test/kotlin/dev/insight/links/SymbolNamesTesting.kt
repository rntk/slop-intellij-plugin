package dev.insight.links

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer

/** Lets [ProjectSymbols.names] see light-fixture files, which have no ids for the project filter, until [parent] is disposed. */
internal fun unfilteredSymbolNames(project: Project, parent: Disposable) {
    val names = project.service<ProjectSymbolNames>()
    names.filterIds = false
    Disposer.register(parent) { names.filterIds = true }
}
