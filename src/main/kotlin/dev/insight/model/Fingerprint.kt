package dev.insight.model

import dev.insight.core.Hashing

internal fun reviewFingerprint(vararg values: String): String = Hashing.sha256(*values)
