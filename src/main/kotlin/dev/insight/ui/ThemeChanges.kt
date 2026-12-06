package dev.insight.ui

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.messages.MessageBusConnection

/**
 * Runs [onChange] after every Look-and-Feel switch until [parent] is disposed.
 * Returns null when there is no application, as in plain JUnit tests.
 */
internal fun onThemeChange(
    parent: Disposable,
    onChange: () -> Unit,
): MessageBusConnection? =
    ApplicationManager.getApplication()?.messageBus?.connect(parent)?.apply {
        subscribe(LafManagerListener.TOPIC, LafManagerListener { onChange() })
    }
