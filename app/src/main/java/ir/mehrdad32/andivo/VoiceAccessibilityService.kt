package ir.mehrdad32.andivo

import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.sqrt

class VoiceAccessibilityService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var windowManager: WindowManager? = null
    private var overlay: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var statusView: TextView? = null
    private var waveform: WaveformView? = null
    private var micButton: Button? = null
    @Volatile private var recording = false
    @Volatile private var recorder: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audio = ArrayList<Float>(16000 * 30)
    private var lastImeBounds = Rect()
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
                    lastImeBounds = bounds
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
        val height = dp(52)
        val y = max(0, imeBounds.top - height)
        val params = overlayParams ?: WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
        }.also { overlayParams = it }

        params.y = y
        params.width = resources.displayMetrics.widthPixels
        params.height = height
        try {
            if (bar.parent == null) wm.addView(bar, params) else wm.updateViewLayout(bar, params)
        } catch (_: Exception) {
            // The accessibility service may reconnect while the window is being removed.
        }
    }

    private fun createOverlay(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setBackgroundColor(0xF21B2433.toInt())
            elevation = dp(8).toFloat()
        }
        statusView = TextView(this).apply {
            text = "AndiVo آماده است"
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
        }
        waveform = WaveformView(this).apply { visibility = View.GONE }
        micButton = Button(this).apply {
            text = "🎙"
            textSize = 19f
            isAllCaps = false
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF168B62.toInt())
            setOnClickListener { toggleRecording() }
        }
        container.addView(statusView, LinearLayout.LayoutParams(0, -1, 1f))
        container.addView(waveform, LinearLayout.LayoutParams(dp(104), -1))
        container.addView(micButton, LinearLayout.LayoutParams(dp(58), -1))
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
        waveform?.visibility = View.VISIBLE
        micButton?.text = "■"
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
        micButton?.text = "…"
        setStatus("در حال تبدیل گفتار به متن...")
        waveform?.visibility = View.VISIBLE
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
                micButton?.text = "🎙"
                waveform?.visibility = View.GONE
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
        statusView?.text = message
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private class WaveformView(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF38D996.toInt()
            strokeWidth = dpStatic(context, 3).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        @Volatile private var level = 0.08f
        private val bars = FloatArray(17) { 0.1f }

        fun setLevel(value: Float) {
            level = (value * 8f).coerceIn(0.08f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val center = height / 2f
            val step = width.toFloat() / (bars.size + 1)
            for (i in bars.indices) {
                val envelope = 0.25f + 0.75f * kotlin.math.abs(kotlin.math.sin(i * 0.72 + System.nanoTime() / 180_000_000.0)).toFloat()
                bars[i] = (level * envelope).coerceIn(0.08f, 1f)
                val half = max(dpStatic(context, 3).toFloat(), bars[i] * height * 0.42f)
                val x = step * (i + 1)
                canvas.drawLine(x, center - half, x, center + half, paint)
            }
            if (visibility == View.VISIBLE) postInvalidateDelayed(90)
        }

        companion object {
            private fun dpStatic(context: android.content.Context, value: Int) =
                (value * context.resources.displayMetrics.density).toInt()
        }
    }
}
