package dev.insight.apilog

/** Whether API traffic is recorded: an application service, so the logs need not know where the choice is stored. */
internal interface ApiTrafficRecording {
    val recordApiTraffic: Boolean
}
