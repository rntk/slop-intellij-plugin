package dev.insight.core

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable

/**
 * Runs [block] in a read action on the calling thread and returns its result, waiting for a pending write action if
 * needed. For short reads from code that is not a coroutine; prefer `readAction` in suspending code.
 */
fun <T> readSynchronously(block: () -> T): T =
    ApplicationManager.getApplication().runReadAction(Computable { block() })
