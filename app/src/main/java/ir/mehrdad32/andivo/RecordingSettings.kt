package ir.mehrdad32.andivo

internal object RecordingSettings {
    const val PREFS_NAME = "recording_settings"
    const val KEY_AUTO_STOP_ENABLED = "silence_auto_stop_enabled"
    const val KEY_SILENCE_SECONDS = "silence_auto_stop_seconds"
    const val KEY_SPEECH_SENSITIVITY = "speech_detection_sensitivity"

    const val DEFAULT_SILENCE_SECONDS = 3
    const val MIN_SPEECH_SENSITIVITY = 1
    const val MAX_SPEECH_SENSITIVITY = 10
    const val DEFAULT_SPEECH_SENSITIVITY = 6
    private const val MAX_RMS_THRESHOLD = 0.024f
    private const val MIN_RMS_THRESHOLD = 0.003f

    fun speechRmsThreshold(sensitivity: Int): Float {
        val bounded = sensitivity.coerceIn(MIN_SPEECH_SENSITIVITY, MAX_SPEECH_SENSITIVITY)
        val progress = (bounded - MIN_SPEECH_SENSITIVITY).toFloat() /
            (MAX_SPEECH_SENSITIVITY - MIN_SPEECH_SENSITIVITY)
        return MAX_RMS_THRESHOLD - progress * (MAX_RMS_THRESHOLD - MIN_RMS_THRESHOLD)
    }
    const val MIN_SILENCE_SECONDS = 1
    const val MAX_SILENCE_SECONDS = 10
}
