package dev.insight.settings

import dev.insight.apilog.ApiTrafficRecording

/** The "record API traffic" choice of [ChatSettings], read on every use so changes apply at once. */
internal class ChatSettingsApiTrafficRecording : ApiTrafficRecording {
    override val recordApiTraffic: Boolean get() = ChatSettings.getInstance().recordApiTraffic
}
