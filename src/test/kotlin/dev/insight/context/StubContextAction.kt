package dev.insight.context

/** A context action that records what it was asked to perform. */
internal class StubContextAction(
    override val id: String,
    override val group: String = "Copy",
    override val title: String = id,
    override val order: Int = 0,
    private val available: (ContextRequest) -> Boolean = { true },
) : ContextAction {
    val performed = mutableListOf<ContextRequest>()

    override fun isAvailable(request: ContextRequest) = available(request)

    override fun perform(request: ContextRequest) {
        performed += request
    }
}
