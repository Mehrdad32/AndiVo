package ir.mehrdad32.andivo

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

object ModelManager {
    private const val BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/"

    fun modelFiles(context: Context): Triple<File, File, File> {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        return Triple(
            File(dir, "en-fa.tzf"),
            File(dir, "silero_vad.onnx"),
            File(dir, "tinylid.bin")
        )
    }

    fun isReady(context: Context): Boolean {
        val (asr, vad, lid) = modelFiles(context)
        return asr.length() > 1_000_000 && vad.length() > 10_000 && lid.length() > 100_000
    }

    fun download(context: Context, progress: (String) -> Unit) {
        val (asr, vad, lid) = modelFiles(context)
        downloadGzip("en-fa.tzf.gz", asr, progress)
        downloadGzip("silero_vad.onnx.gz", vad, progress)
        downloadGzip("tinylid.bin.gz", lid, progress)
    }

    private fun downloadGzip(name: String, destination: File, progress: (String) -> Unit) {
        if (destination.exists() && destination.length() > 10_000) return
        val temp = File(destination.parentFile, destination.name + ".part")
        val connection = (URL(BASE + name).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "AndiVo/0.1 Android")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Download failed ($name): HTTP ${connection.responseCode}")
            }
            progress("Downloading $name")
            GZIPInputStream(BufferedInputStream(connection.inputStream)).use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            if (!temp.renameTo(destination)) {
                destination.delete()
                if (!temp.renameTo(destination)) throw IllegalStateException("Cannot save ${destination.name}")
            }
        } finally {
            connection.disconnect()
            temp.delete()
        }
    }
}
