package dev.insight

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.PropertyKey

private const val BUNDLE = "messages.InsightBundle"

internal object InsightBundle {
    private val bundle = DynamicBundle(InsightBundle::class.java, BUNDLE)

    @Nls
    fun message(
        @PropertyKey(resourceBundle = BUNDLE) key: String,
        vararg params: Any,
    ): String = bundle.getMessage(key, *params)
}
