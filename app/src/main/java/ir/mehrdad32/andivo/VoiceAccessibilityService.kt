package ir.mehrdad32.andivo

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.sqrt

class VoiceAccessibilityService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var windowManager: WindowManager? = null
    private var overlay: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var micButton: ImageButton? = null
    @Volatile private var recording = false
    @Volatile private var recorder: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audio = ArrayList<Float>(16000 * 30)
    private var isTranscribing = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        main.post(checkKeyboard)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        main.removeCallbacks(checkKeyboard)
        main.post(checkKeyboard)
    }

    override fun onInterrupt() {
        stopRecordingAndDiscard()
        hideOverlay()
    }

    override fun onDestroy() {
        stopRecordingAndDiscard()
        hideOverlay()
        main.removeCallbacks(checkKeyboard)
        worker.shutdownNow()
        super.onDestroy()
    }

    private val checkKeyboard = object : Runnable {
        override fun run() {
            try {
                val ime = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                if (ime != null) {
                    val bounds = Rect()
                    ime.getBoundsInScreen(bounds)
                    showOverlay(bounds)
                } else if (!recording && !isTranscribing) {
                    hideOverlay()
                }
            } catch (_: Exception) {
                if (!recording && !isTranscribing) hideOverlay()
            }
            main.postDelayed(this, 450)
        }
    }

    private fun showOverlay(imeBounds: Rect) {
        val wm = windowManager ?: return
        val bar = overlay ?: createOverlay().also { overlay = it }
        val size = dp(56)
        val y = max(0, imeBounds.top - size - dp(8))
        val params = overlayParams ?: WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
        }.also { overlayParams = it }

        params.y = y
        params.width = size
        params.height = size
        try {
            if (bar.parent == null) wm.addView(bar, params) else wm.updateViewLayout(bar, params)
        } catch (_: Exception) {
            // The accessibility service may reconnect while the window is being removed.
        }
    }

    private fun createOverlay(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xFF168B62.toInt())
            }
            elevation = dp(8).toFloat()
            contentDescription = "AndiVo voice typing"
        }
        micButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            contentDescription = "شروع ضبط گفتار"
            scaleType = android.widget.ImageView.ScaleType.CENTER
            setPadding(0, 0, 0, 0)
            background = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            setOnClickListener { toggleRecording() }
        }
        container.addView(micButton, LinearLayout.LayoutParams(-1, -1))
        return container
    }

    private fun hideOverlay() {
        val view = overlay ?: return
        try {
            if (view.parent != null) windowManager?.removeView(view)
        } catch (_: Exception) { }
        overlay = null
        overlayParams = null
    }

    private fun toggleRecording() {
        if (isTranscribing) return
        if (recording) stopAndTranscribe() else startRecording()
    }

    private fun startRecording() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            setStatus("ابتدا مجوز میکروفون را در AndiVo فعال کن")
            return
        }
        if (!ModelManager.isReady(this)) {
            setStatus("ابتدا مدل‌ها را در برنامه دانلود کن")
            return
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            setStatus("AudioRecord روی این دستگاه در دسترس نیست")
            return
        }
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16_000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuffer * 2, 8192)
            )
        } catch (e: Exception) {
            setStatus("خطای میکروفون: ${e.message}")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            setStatus("راه‌اندازی میکروفون ناموفق بود")
            return
        }

        synchronized(audio) { audio.clear() }
        recorder = record
        recording = true
        micButton?.setImageResource(R.drawable.ic_stop)
        micButton?.contentDescription = "توقف ضبط گفتار"
        setStatus("در حال شنیدن...")
        record.startRecording()

        audioThread = Thread {
            val buffer = ShortArray(1024)
            while (recording) {
                val count = try {
                    record.read(buffer, 0, buffer.size)
                } catch (_: Exception) { -1 }
                if (count <= 0) break
                var sum = 0.0
                synchronized(audio) {
                    for (i in 0 until count) {
                        val sample = buffer[i] / 32768f
                        audio.add(sample)
                        sum += sample * sample
                    }
                }
                val level = sqrt(sum / count).toFloat()
                main.post { waveform?.setLevel(level) }
                if (audio.size >= 16_000 * 90) {
                    main.post { if (recording) stopAndTranscribe() }
                    break
                }
            }
        }.apply { name = "AndiVo-AudioCapture"; start() }
    }

    private fun stopAndTranscribe() {
        if (!recording) return
        recording = false
        try { recorder?.stop() } catch (_: Exception) { }
        recorder?.release()
        recorder = null
        micButton?.isEnabled = false
        micButton?.setImageResource(R.drawable.ic_stop)
        setStatus("در حال تبدیل گفتار به متن...")
                val captured = synchronized(audio) { audio.toFloatArray() }
        isTranscribing = true
        worker.execute {
            val result = try {
                val initError = NativeAsr.initialize(this)
                if (initError != null) "ERROR:$initError"
                else if (captured.isEmpty()) "ERROR:صدایی ضبط نشد"
                else NativeAsr.transcribe(captured).ifBlank { "ERROR:متنی تشخیص داده نشد" }
            } catch (e: Exception) {
                "ERROR:${e.message ?: "خطای موتور تشخیص"}"
            }
            main.post {
                isTranscribing = false
                micButton?.isEnabled = true
                micButton?.setImageResource(R.drawable.ic_mic)
                micButton?.contentDescription = "شروع ضبط گفتار"
                if (result.startsWith("ERROR:")) {
                    setStatus(result.removePrefix("ERROR:"))
                } else if (result.isBlank()) {
                    setStatus("متنی تشخیص داده نشد")
                } else {
                    val inserted = insertAtFocusedField(result)
                    setStatus(if (inserted) "متن درج شد ✓" else "متن آماده بود، اما فیلد فعال قابل ویرایش نیست")
                }
                synchronized(audio) { audio.clear() }
            }
        }
    }

    private fun stopRecordingAndDiscard() {
        recording = false
        try { recorder?.stop() } catch (_: Exception) { }
        recorder?.release()
        recorder = null
        synchronized(audio) { audio.clear() }
    }

    private fun insertAtFocusedField(transcript: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!node.isEditable || node.isPassword) return false
        val old = node.text?.toString().orEmpty()
        val start = node.textSelectionStart.takeIf { it >= 0 } ?: old.length
        val end = node.textSelectionEnd.takeIf { it >= 0 } ?: start
        val left = old.substring(0, start.coerceIn(0, old.length))
        val right = old.substring(end.coerceIn(0, old.length))
        val combined = left + transcript + right
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        val changed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (changed) {
            val cursor = left.length + transcript.length
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
                }
            )
        }
        return changed
    }

    private fun setStatus(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

}
