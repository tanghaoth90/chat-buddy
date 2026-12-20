package dev.oral.peer

internal enum class SpeechRoute { SILENT, LOCAL, CLOUD }

internal enum class TtsScene(val key: String, val label: String) {
    DAILY("daily", "日常练习"),
    FLUENT("fluent", "流畅交流");

    fun route(muted: Boolean, manual: Boolean = false): SpeechRoute = when {
        muted && !manual -> SpeechRoute.SILENT
        muted || this == DAILY -> SpeechRoute.LOCAL
        else -> SpeechRoute.CLOUD
    }

    companion object {
        fun resolve(saved: String?, legacyLocal: Boolean?): TtsScene =
            entries.firstOrNull { it.key == saved } ?: if (legacyLocal == false) FLUENT else DAILY
    }
}

internal fun canPreheat(visible: Boolean, interactive: Boolean, batterySaver: Boolean, battery: Int): Boolean =
    visible && interactive && !batterySaver && battery >= 20
