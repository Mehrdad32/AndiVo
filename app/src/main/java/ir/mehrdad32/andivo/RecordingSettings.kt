package ir.mehrdad32.andivo

internal object RecordingSettings {
    const val PREFS_NAME = "recording_settings"
    const val KEY_AUTO_STOP_ENABLED = "silence_auto_stop_enabled"
    const val KEY_SILENCE_SECONDS = "silence_auto_stop_seconds"

    const val DEFAULT_SILENCE_SECONDS = 3
    const val MIN_SILENCE_SECONDS = 1
    const val MAX_SILENCE_SECONDS = 10
}
