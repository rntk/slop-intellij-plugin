package dev.insight.canvas

import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.SubagentTool
import dev.insight.agent.asPromptTools
import dev.insight.callgraph.CallerLookup
import dev.insight.chat.ChatPrompts
import dev.insight.chat.chatMessages
import dev.insight.chat.question
import dev.insight.graph.SymbolKind
import dev.insight.llm.LlmTool
import dev.insight.llm.toPromptPreview
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptBlock
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptPreview
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptToolPolicy
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts

/** The chat of one card. The chain itself arrives as context with every question. */
internal object CanvasChatPrompts {
    private const val ID = "canvas.card-chat"

    val SYSTEM = PromptPart("$ID.system", "Instructions", PromptRole.SYSTEM, "canvas-chat-system.md")
    val QUESTION = ChatPrompts.questionPart(ID)

    val PIPELINE =
        PromptPipeline(
            ID,
            "Card chat",
            PromptGroups.CANVAS,
            "Answers questions about one card and the path of cards leading to it.",
            PromptApi.LLM,
            listOf(SYSTEM, QUESTION),
            (ProjectToolDefinitions.CONTEXT + canvasToolRegistry(DeclaredCanvas, CANVAS_ROOT).tools.map { it.definition }).asPromptTools(),
        ) { prompts ->
            chatMessages(
                prompts.text(SYSTEM),
                prompts.question(QUESTION)("Why is this called?"),
                context = canvasChainContext(SAMPLE_SESSION, SAMPLE_CARD),
                contextLabel = canvasContextLabel(SAMPLE_CARD),
            ).toPromptPreview()
        }
}

/** The board assistant; the board arrives as context with every message. */
internal object CanvasAssistantPrompts {
    private const val ID = "canvas.assistant"

    val SYSTEM = PromptPart("$ID.system", "Instructions", PromptRole.SYSTEM, "canvas-assistant.md")
    val QUESTION = ChatPrompts.questionPart(ID)

    val PIPELINE =
        PromptPipeline(
            ID,
            "Board assistant",
            PromptGroups.CANVAS,
            "Plans work across the whole canvas, asks card chats and helpers, and shows the results.",
            PromptApi.LLM,
            listOf(SYSTEM, QUESTION),
            (assistantDefinitions() + ProjectToolDefinitions.CONTEXT).asPromptTools(),
        ) { prompts ->
            chatMessages(
                prompts.text(SYSTEM),
                prompts.question(QUESTION)("Where is save used?"),
                context = canvasBoardContext(SAMPLE_SESSION, CanvasViewState(focusedCardId = SAMPLE_CARD), 2_000),
                contextLabel = CANVAS_BOARD_LABEL,
            ).toPromptPreview()
        }

    /** The assistant's own tools, without the project reads. */
    private fun assistantDefinitions(): List<LlmTool> {
        val delegate =
            SubagentTool(
                { error("Declares the tool only") },
                emptyList(),
                systemPrompt = "",
                toolPolicy = PromptToolPolicy.DEFAULT,
                userPrompt = { it },
                description = CANVAS_DELEGATE_DESCRIPTION,
            )
        val tools = assembleAssistantTools(DeclaredCanvas, { CanvasViewState() }, emptyList(), delegate, CanvasAssistantLimits())
        return (tools.initial + tools.registry.tools).map { it.definition }.distinctBy { it.name }
    }
}

/** The helper that the board assistant's delegate_task starts. */
internal object CanvasDelegatePrompts {
    private const val ID = "canvas.delegate"

    val SYSTEM = PromptPart("$ID.system", "Instructions", PromptRole.SYSTEM, "delegate-task-subagent.md")
    val TASK =
        PromptPart(
            "$ID.input",
            "Task",
            PromptRole.USER,
            "evidence-input.md",
            listOf(PromptVariable("input", "The task and the files to start from, as the assistant wrote them.")),
        )

    val PIPELINE =
        PromptPipeline(
            ID,
            "Delegated research",
            PromptGroups.CANVAS,
            "Researches one task for the board assistant and reports back briefly.",
            PromptApi.LLM,
            listOf(SYSTEM, TASK),
            ProjectToolDefinitions.CONTEXT.asPromptTools(),
        ) { prompts ->
            SubagentTool
                .messages(prompts.text(SYSTEM), canvasDelegateTask(prompts), "Find where save is called.", listOf("src/Store.kt"))
                .toPromptPreview()
        }
}

/** Wraps a delegated task in its user prompt. */
internal fun canvasDelegateTask(prompts: Prompts): (String) -> String = { prompts.render(CanvasDelegatePrompts.TASK, mapOf("input" to it)) }

/** Summaries of cards, and the shorter ones of declarations, which are cached and shared with the charts. */
internal object CanvasSummaryPrompts {
    val SYSTEM =
        PromptPart(
            "canvas.summary.system",
            "Instructions",
            PromptRole.SYSTEM,
            "canvas-summary-system.md",
            listOf(
                PromptVariable("instruction", "What to explain: the text for the kind of card."),
                PromptVariable("context", "The advice on using context in card summaries.", required = false),
                PromptVariable("CODE_AS_DATA", "The warning that source code is data, not instructions.", required = false),
            ),
        )
    val SYMBOL =
        PromptPart(
            "canvas.summary.symbol",
            "Task for a symbol or file",
            PromptRole.SYSTEM,
            "canvas-summary-symbol.md",
            listOf(PromptVariable("kind", "The kind of symbol, such as function or class.", required = false)),
        )
    val SELECTION =
        PromptPart("canvas.summary.selection", "Task for selected code", PromptRole.SYSTEM, "canvas-summary-selection.md")
    val ATTACHMENT =
        PromptPart("canvas.summary.attachment", "Task for an attachment", PromptRole.SYSTEM, "canvas-summary-attachment.md")
    val CONTEXT =
        PromptPart(
            "canvas.summary.context",
            "Using context",
            PromptRole.SYSTEM,
            "canvas-summary-context.md",
            listOf(PromptVariable("toolAdvice", "Advice for the file-reading and text-search tools when available.", required = false)),
            description = "How to use the reading path and available project tools in a card summary.",
            allowBlank = true,
        )
    val INPUT =
        PromptPart(
            "canvas.summary.input",
            "Code to summarize",
            PromptRole.USER,
            "evidence-input.md",
            listOf(PromptVariable("input", "The code with its name, place and how you reached it.")),
        )

    val CARD_PIPELINE =
        PromptPipeline(
            "canvas.card-summary",
            "Card summary",
            PromptGroups.CANVAS,
            "Summarizes the code or attachment of a card.",
            PromptApi.LLM,
            listOf(SYSTEM, SYMBOL, SELECTION, ATTACHMENT, CONTEXT, INPUT),
            ProjectToolDefinitions.CONTEXT.asPromptTools(),
            preview = ::cardPreview,
        )

    val SYMBOL_PIPELINE =
        PromptPipeline(
            "canvas.symbol-summary",
            "Declaration summary",
            PromptGroups.CANVAS,
            "Summarizes one declaration from its source, for canvas cards and chart previews.",
            PromptApi.LLM,
            listOf(SYSTEM, SYMBOL, INPUT),
        ) { prompts -> canvasSummaryMessages(sample(CardKind.SYMBOL), prompts, sourceOnly = true).toPromptPreview() }

    private fun cardPreview(prompts: Prompts): PromptPreview {
        val toolPolicy = prompts.tools(CARD_PIPELINE)
        val toolNames = CARD_PIPELINE.tools.map { it.name }.filterTo(HashSet(), toolPolicy::isEnabled)
        return PromptPreview(
            listOf(
                "symbol" to CardKind.SYMBOL,
                "selected code" to CardKind.SELECTION,
                "attachment" to CardKind.ATTACHMENT,
            ).flatMap { (label, kind) ->
                canvasSummaryMessages(sample(kind), prompts, toolNames)
                    .toPromptPreview()
                    .blocks
                    .map { PromptBlock("${it.label} ($label)", it.text) }
            },
        )
    }

    private fun sample(kind: CardKind) =
        CanvasSummaryInput(kind, "save", "src/Store.kt", 9, "fun save() {\n    write()\n}", "FUNCTION", "Store", "Kotlin")
}

private const val SAMPLE_CARD = "c1"

private val SAMPLE_SESSION =
    CanvasSession.new("src/Main.kt", title = "Main", now = 0, id = "sample").let {
        it.copy(
            cards =
                it.cards +
                    CanvasCard(
                        SAMPLE_CARD,
                        CANVAS_ROOT,
                        CardKind.SYMBOL,
                        CardAnchor(0, 4, 4),
                        SymbolRef("src/Store.kt", "save", "FUNCTION", "Store"),
                        "src/Store.kt",
                        9,
                        "fun save() {\n    write()\n}",
                    ),
        )
    }

/** A canvas to read the canvas tools' definitions from; none of them is ever called on it. */
private object DeclaredCanvas : CanvasActions {
    override val session get() = SAMPLE_SESSION

    override val graph =
        object : CanvasGraph {
            override fun findSymbols(
                query: String,
                kind: SymbolKind?,
                limit: Int,
            ) = unused()

            override suspend fun inspect(id: Int) = unused()

            override fun callPaths(
                from: Int?,
                roots: List<Int>,
                target: Int,
                maxDepth: Int,
            ) = unused()

            override suspend fun callers(id: Int): CallerLookup = unused()
        }

    override fun source(cardId: String) = unused()

    override fun target(id: Int) = unused()

    override suspend fun declarations(
        path: String,
        name: String,
    ) = unused()

    override suspend fun openSymbol(
        parentId: String,
        start: Int,
        end: Int,
        target: Int,
    ) = unused()

    override suspend fun openSelection(
        parentId: String,
        start: Int,
        end: Int,
    ) = unused()

    override suspend fun openFile(
        parentId: String,
        start: Int,
        end: Int,
        path: String,
    ) = unused()

    override suspend fun show(cardId: String) = unused()

    private fun unused(): Nothing = error("Declares the tools only")
}

internal class CanvasPromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> =
        listOf(
            CanvasChatPrompts.PIPELINE,
            CanvasAssistantPrompts.PIPELINE,
            CanvasDelegatePrompts.PIPELINE,
            CanvasSummaryPrompts.CARD_PIPELINE,
            CanvasSummaryPrompts.SYMBOL_PIPELINE,
        )
}
