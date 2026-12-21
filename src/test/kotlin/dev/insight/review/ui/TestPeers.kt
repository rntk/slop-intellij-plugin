package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import java.awt.Component

/**
 * Gives headless [component] its peer, as a window would, and takes the peer away when [parent] is disposed. Link panes
 * with a peer listen to the light project's shared link service until removeNotify, so a peer left behind keeps collecting
 * declared names during later tests, including while the light project is temporarily disposed between them.
 */
internal fun addTestPeer(
    component: Component,
    parent: Disposable,
) {
    if (component.isDisplayable) return
    component.addNotify()
    Disposer.register(parent) {
        ApplicationManager.getApplication().invokeAndWait { if (component.isDisplayable) component.removeNotify() }
    }
}
