package dev.insight.prompts

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.ExtensionPointName
import kotlinx.coroutines.CancellationException

/**
 * The pipelines of one feature package, for the prompt settings (extension point `dev.insight.promptContributor`).
 * Register one per package in `plugin.xml`; pipelines are listed in registration order. It is only asked for
 * descriptions, so it must not need a project or read settings.
 */
interface PromptContributor {
    fun pipelines(): List<PromptPipeline>

    companion object {
        val EP_NAME: ExtensionPointName<PromptContributor> = ExtensionPointName.create("dev.insight.promptContributor")
    }
}

/** All registered pipelines. Ids are unique, and a part id stands for the same [PromptPart] wherever it is used. */
class PromptCatalog private constructor(
    val pipelines: List<PromptPipeline>,
) {
    private val pipelinesById = pipelines.associateBy { it.id }
    private val partsById = pipelines.flatMap { it.parts }.associateBy { it.id }

    fun pipeline(id: String): PromptPipeline? = pipelinesById[id]

    fun part(id: String): PromptPart? = partsById[id]

    /** The pipelines an edit of the part affects; more than one for a shared part. */
    fun pipelinesUsing(partId: String): List<PromptPipeline> = pipelines.filter { pipeline -> pipeline.parts.any { it.id == partId } }

    companion object {
        private val LOG = logger<PromptCatalog>()

        /** The catalog of this IDE. A broken contributor is logged and left out, so that the others keep working. */
        fun load(): PromptCatalog =
            of(PromptContributor.EP_NAME.extensionList) { contributor, error ->
                LOG.warn("Prompts of ${contributor.javaClass.name} are not available", error)
            }

        /**
         * Collects the pipelines of [contributors]. One that throws, repeats a pipeline id, redefines a part of another
         * one, or has an unusable default text goes to [onBroken] and contributes nothing. By default, that throws.
         */
        fun of(
            contributors: List<PromptContributor>,
            onBroken: (PromptContributor, Throwable) -> Unit = { contributor, error ->
                throw IllegalStateException("${contributor.javaClass.name}: ${error.message}", error)
            },
        ): PromptCatalog {
            val pipelines = LinkedHashMap<String, PromptPipeline>()
            val parts = HashMap<String, PromptPart>()
            for (contributor in contributors) {
                val newPipelines = LinkedHashMap<String, PromptPipeline>()
                val newParts = HashMap<String, PromptPart>()
                try {
                    for (pipeline in contributor.pipelines()) {
                        check(pipeline.id !in pipelines && newPipelines.put(pipeline.id, pipeline) == null) {
                            "Prompt pipeline id '${pipeline.id}' is already in use"
                        }
                        for (part in pipeline.parts) {
                            val known = parts[part.id] ?: newParts.putIfAbsent(part.id, part)
                            check(known == null || known == part) {
                                "Prompt part id '${part.id}' of '${pipeline.id}' is already in use by a different part"
                            }
                            part.checkDefault()
                        }
                    }
                } catch (e: Throwable) {
                    // Failed object initializers are Errors, and must not take the other contributors down either.
                    if (e is ControlFlowException || e is CancellationException || e is VirtualMachineError) throw e
                    onBroken(contributor, e)
                    continue
                }
                pipelines += newPipelines
                parts += newParts
            }
            return PromptCatalog(pipelines.values.toList())
        }
    }
}
