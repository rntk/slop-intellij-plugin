package dev.insight.callgraph

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.PsiReference
import dev.insight.graph.CallOperation
import kotlinx.coroutines.CancellationException

private val LOG = logger<CallResolution>()

/** Read-action-only result from a language adapter. An empty target list still describes a real source occurrence. */
data class CallResolution(
    val callee: PsiElement,
    val targets: List<PsiElement>,
    val receiver: PsiElement? = null,
    val operation: CallOperation = CallOperation.INVOKE,
    val receiverType: String? = null,
    /** The receiver type is unknown; [targets] were matched by member name, as the editor's Go to Declaration does. */
    val byName: Boolean = false,
    /** Name matches too generic to present as targets ([byName] caps them); the user may pick one to continue. */
    val choices: List<PsiElement> = emptyList(),
)

/** Safe range of [reference] within its element, or null when a PSI implementation reports an invalid range. */
internal fun referenceRange(reference: PsiReference): TextRange? =
    try {
        reference.rangeInElement.shiftRight(reference.element.textRange.startOffset)
    } catch (_: IllegalArgumentException) {
        null
    }

/** Reference candidates split by [ResolveResult.isValidResult]: [targets] are confirmed, [rejected] only match by name or shape. */
internal data class ResolvedCandidates(
    val targets: List<PsiElement>,
    val rejected: List<PsiElement> = emptyList(),
)

/**
 * Resolve every candidate, keeping cancellation visible and isolating failures in individual references.
 * With [inferredOnly], candidates a language support reports as name matches (see [CallGraphLanguageSupport.isNameMatch]) are dropped.
 * Candidates the language does not confirm (see [CallGraphLanguageSupport.isConfirmed]) are not targets.
 */
internal fun resolveTargets(reference: PsiReference): List<PsiElement> = resolveTargets(reference, inferredOnly = false)

internal fun resolveTargets(
    reference: PsiReference,
    inferredOnly: Boolean,
): List<PsiElement> = resolveCandidates(reference, inferredOnly).targets

/**
 * Like [resolveTargets], but keeps the unconfirmed candidates, such as the overloads of a Java call whose arguments
 * match none of them, so a caller that offers choices can still use them without presenting them as resolved.
 */
internal fun resolveCandidates(
    reference: PsiReference,
    inferredOnly: Boolean = false,
): ResolvedCandidates =
    try {
        val supports = CallGraphLanguageSupport.EP_NAME.extensionList

        fun unwrap(target: PsiElement) = supports.firstNotNullOfOrNull { it.unwrapImport(target) } ?: target
        if (reference is PsiPolyVariantReference) {
            val results =
                reference
                    .multiResolve(false)
                    .filter { result -> !inferredOnly || supports.none { it.isNameMatch(result) } }
            val (confirmed, unconfirmed) =
                results.partition { result ->
                    supports.firstNotNullOfOrNull { it.isConfirmed(result) }
                        ?: result.isValidResult
                }
            val targets = confirmed.mapNotNull { it.element }.map(::unwrap).distinct()
            ResolvedCandidates(
                targets,
                unconfirmed
                    .mapNotNull { it.element }
                    .map(::unwrap)
                    .distinct()
                    .filter { it !in targets },
            )
        } else {
            ResolvedCandidates(listOfNotNull(reference.resolve()).map(::unwrap).distinct())
        }
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: Exception) {
        if (e is CancellationException || e is ControlFlowException) throw e
        LOG.warn("Call graph reference resolution failed (${reference.javaClass.name})", e)
        ResolvedCandidates(emptyList())
    }
