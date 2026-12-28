package ir.mehrdad32.andivo

import android.content.Context
import org.json.JSONArray
import java.io.File

object NativeAsr {
    @Volatile private var initialized = false
    @Volatile private var initError: String? = null

    init {
        System.loadLibrary("andivo_native")
    }

    external fun nativeInit(asrPath: String, vadPath: String, lidPath: String): String?
    external fun nativeTranscribe(samples: FloatArray): String

    @Synchronized
    fun initialize(context: Context): String? {
        if (initialized) return null
        initError?.let { return it }
        val (asr, vad, lid) = ModelManager.modelFiles(context)
        if (!asr.exists() || !vad.exists() || !lid.exists()) return "مدل‌ها هنوز دانلود نشده‌اند."
        val error = nativeInit(asr.absolutePath, vad.absolutePath, lid.absolutePath)
        if (error == null) initialized = true else initError = error
        return error
    }

    fun transcribe(samples: FloatArray): String {
        val raw = nativeTranscribe(samples)
        val output = StringBuilder()
        raw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            try {
                val items = JSONArray(line)
                for (i in 0 until items.length()) {
                    val text = items.optJSONObject(i)?.optString("text").orEmpty()
                    if (text.isNotBlank()) {
                        if (output.isNotEmpty()) output.append(' ')
                        output.append(text)
                    }
                }
            } catch (_: Exception) {
                // Preserve a diagnostic returned by native code.
                if (line.startsWith("ERROR:")) return line.removePrefix("ERROR:")
            }
        }
        return output.toString().trim()
    }
}
