package ir.mehrdad32.andivo

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class VoiceAccessibilityService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var windowManager: WindowManager? = null
    private var control: VoiceControlView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    @Volatile private var recording = false
    @Volatile private var recorder: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audio = ArrayList<Float>(16_000 * 30)
    private var isTranscribing = false
    private val prefs by lazy { getSharedPreferences("floating_control", Context.MODE_PRIVATE) }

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
        val view = control ?: VoiceControlView(this).also {
            control = it
            it.setOnTouchListener(createDragListener())
        }
        val size = dp(56)
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val hasSavedPosition = prefs.contains("x") && prefs.contains("y")
        val x = if (hasSavedPosition) prefs.getInt("x", screenWidth - size - dp(12))
                else screenWidth - size - dp(12)
        val y = if (hasSavedPosition) prefs.getInt("y", imeBounds.top - size - dp(8))
                else imeBounds.top - size - dp(8)
        val params = overlayParams ?: WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
        }.also { overlayParams = it }
        params.width = size
        params.height = size
        val alreadyAttached = view.parent != null
        if (!alreadyAttached) {
            params.x = x.coerceIn(0, max(0, screenWidth - size))
            params.y = y.coerceIn(0, max(0, screenHeight - size))
        }
        try {
            if (!alreadyAttached) wm.addView(view, params) else wm.updateViewLayout(view, params)
        } catch (_: Exception) { }
    }

    private fun createDragListener() = View.OnTouchListener { view, event ->
        val wm = windowManager ?: return@OnTouchListener false
        val params = overlayParams ?: return@OnTouchListener false
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.setTag(R.id.drag_start_x, event.rawX)
                view.setTag(R.id.drag_start_y, event.rawY)
                view.setTag(R.id.drag_origin_x, params.x)
                view.setTag(R.id.drag_origin_y, params.y)
                view.setTag(R.id.drag_moved, false)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - (view.getTag(R.id.drag_start_x) as Float)
                val dy = event.rawY - (view.getTag(R.id.drag_start_y) as Float)
                if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop ||
                    (view.getTag(R.id.drag_moved) as Boolean)) {
                    view.setTag(R.id.drag_moved, true)
                    val width = resources.displayMetrics.widthPixels
                    val height = resources.displayMetrics.heightPixels
                    params.x = ((view.getTag(R.id.drag_origin_x) as Int) + dx.toInt()).coerceIn(0, max(0, width - dp(56)))
                    params.y = ((view.getTag(R.id.drag_origin_y) as Int) + dy.toInt()).coerceIn(0, max(0, height - dp(56)))
                    try { wm.updateViewLayout(view, params) } catch (_: Exception) { }
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (view.getTag(R.id.drag_moved) as? Boolean == true) {
                    prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    toggleRecording()
                }
                true
            }
            else -> true
        }
    }

    private fun hideOverlay() {
        val view = control ?: return
        try {
            if (view.parent != null) windowManager?.removeView(view)
        } catch (_: Exception) { }
        control = null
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
        control?.setRecording(true)
        setStatus("در حال شنیدن...")
        try {
            record.startRecording()
        } catch (e: Exception) {
            recording = false
            recorder = null
            record.release()
            control?.setRecording(false)
            setStatus("شروع ضبط ناموفق بود: ${e.message}")
            return
        }

        audioThread = Thread {
            val buffer = ShortArray(1024)
            while (recording) {
                val count = try { record.read(buffer, 0, buffer.size) } catch (_: Exception) { -1 }
                if (count <= 0) break
                var sumSquares = 0.0
                synchronized(audio) {
                    for (i in 0 until count) {
                        val sample = buffer[i] / 32768f
                        audio.add(sample)
                        sumSquares += sample * sample
                    }
                }
                val rms = sqrt(sumSquares / count).toFloat()
                val visualLevel = (rms * 5.0f).coerceIn(0f, 1f)
                main.post { if (recording) control?.setAudioLevel(visualLevel) }
                val reachedLimit = synchronized(audio) { audio.size >= 16_000 * 90 }
                if (reachedLimit) {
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
        control?.setRecording(false)
        control?.setTranscribing(true)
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
                control?.setTranscribing(false)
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
        control?.setRecording(false)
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

    private class VoiceControlView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val circle = RectF()
        private var recording = false
        private var transcribing = false
        private var level = 0f

        fun setRecording(value: Boolean) {
            recording = value
            if (!value) level = 0f
            contentDescription = if (value) "در حال ضبط؛ برای توقف لمس کن، برای جابجایی بکش" else "شروع ضبط گفتار؛ برای جابجایی بکش"
            invalidate()
        }

        fun setTranscribing(value: Boolean) {
            transcribing = value
            invalidate()
        }

        fun setAudioLevel(value: Float) {
            level = value.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val radius = min(w, h) * 0.48f
            paint.color = if (transcribing) 0xFF64748B.toInt() else if (recording) 0xFFE05252.toInt() else 0xFF168B62.toInt()
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy, radius, paint)

            if (recording) {
                paint.color = android.graphics.Color.WHITE
                paint.strokeWidth = w * 0.055f
                paint.strokeCap = Paint.Cap.ROUND
                val scales = floatArrayOf(0.42f, 0.68f, 1.0f, 0.68f, 0.42f)
                val gap = w * 0.105f
                for (i in scales.indices) {
                    val barHeight = w * (0.12f + 0.56f * level * scales[i])
                    val x = cx + (i - 2) * gap
                    canvas.drawLine(x, cy - barHeight / 2f, x, cy + barHeight / 2f, paint)
                }
            } else if (transcribing) {
                paint.color = android.graphics.Color.WHITE
                paint.strokeWidth = w * 0.07f
                paint.strokeCap = Paint.Cap.ROUND
                canvas.drawLine(cx - w * 0.18f, cy, cx + w * 0.18f, cy, paint)
                canvas.drawLine(cx, cy - w * 0.18f, cx, cy + w * 0.18f, paint)
            } else {
                paint.color = android.graphics.Color.WHITE
                paint.strokeWidth = w * 0.07f
                paint.strokeCap = Paint.Cap.ROUND
                paint.style = Paint.Style.STROKE
                val mic = RectF(cx - w * 0.12f, cy - w * 0.25f, cx + w * 0.12f, cy + w * 0.10f)
                canvas.drawRoundRect(mic, w * 0.12f, w * 0.12f, paint)
                val path = Path().apply {
                    moveTo(cx - w * 0.23f, cy - w * 0.02f)
                    cubicTo(cx - w * 0.23f, cy + w * 0.23f, cx + w * 0.23f, cy + w * 0.23f, cx + w * 0.23f, cy - w * 0.02f)
                    moveTo(cx, cy + w * 0.22f)
                    lineTo(cx, cy + w * 0.34f)
                    moveTo(cx - w * 0.13f, cy + w * 0.34f)
                    lineTo(cx + w * 0.13f, cy + w * 0.34f)
                }
                canvas.drawPath(path, paint)
                paint.style = Paint.Style.FILL
            }
        }
    }
}
