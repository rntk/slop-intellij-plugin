package dev.insight.review

import com.google.gson.GsonBuilder

/** Evidence JSON stays readable, including source punctuation. */
internal val reviewJson = GsonBuilder().disableHtmlEscaping().create()
