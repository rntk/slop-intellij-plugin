package dev.insight.settings

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionLimits
import dev.insight.decisions.DecisionRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val LOG = logger<DecisionRequest>()

/**
 * The configured Decisions API, or null when it cannot be set up, so maps keep the groups code built. Reads the password
 * safe on IO.
 */
internal suspend fun configuredDecisions(): DecisionFn? =
    withContext(Dispatchers.IO) {
        try {
            ChatSettings.getInstance().createDecisionsClient().let { client -> client::evaluate }
        } catch (e: Exception) {
            if (e is ControlFlowException || e is CancellationException) throw e
            LOG.info("Map judgments are off: ${e.message}")
            null
        }
    }

/** The limits of the backend chosen in the settings. */
internal fun configuredDecisionLimits(): DecisionLimits =
    ChatSettings.getInstance().state.let { DecisionLimits.of(it.decisionsBackend, it.decisionsContextWindowTokens) }

/** Why the Decisions API cannot be used as configured; null when a client can be made. Makes no request. */
internal suspend fun decisionsSetupProblem(): String? =
    withContext(Dispatchers.IO) {
        try {
            ChatSettings.getInstance().createDecisionsClient()
            null
        } catch (e: Exception) {
            if (e is ControlFlowException || e is CancellationException) throw e
            e.message ?: e.javaClass.simpleName
        }
    }

/** Tells answers of the configured server and model from those of another. */
internal fun decisionsIdentity(): String =
    ChatSettings.getInstance().state.let {
        val server = if (it.decisionsBackend.googleModel == null) it.decisionsUrl.orEmpty().trim() else ""
        "${it.decisionsBackend.name} $server"
    }
