package ir.mehrdad32.andivo

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.max

class VoiceAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "AndiVoOverlay"
        private const val KEYBOARD_POLL_MS = 500L
        private const val EVENT_SCAN_DELAY_MS = 70L
        private const val IME_MISS_GRACE_MS = 1_200L
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var windowManager: WindowManager? = null
    private var overlay: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var micButton: ImageButton? = null
    private var lastImeBounds: Rect? = null
    private var lastImeSeenAt = 0L
    private var eventScanPending = false

    @Volatile private var recording = false
    @Volatile private var recorder: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audio = ArrayList<Float>(16_000 * 30)
    @Volatile private var isTranscribing = false

    private val eventScan = Runnable {
        eventScanPending = false
        scanKeyboard()
    }

    private val keyboardPoll = object : Runnable {
        override fun run() {
            scanKeyboard()
            main.postDelayed(this, KEYBOARD_POLL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        main.removeCallbacks(keyboardPoll)
        main.post(keyboardPoll)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!eventScanPending) {
            eventScanPending = true
            main.postDelayed(eventScan, EVENT_SCAN_DELAY_MS)
        }
    }

    override fun onInterrupt() {
        main.removeCallbacks(keyboardPoll)
        main.removeCallbacks(eventScan)
        eventScanPending = false
        stopRecordingAndDiscard()
        hideOverlay()
    }

    override fun onDestroy() {
        main.removeCallbacks(keyboardPoll)
        main.removeCallbacks(eventScan)
        eventScanPending = false
        stopRecordingAndDiscard()
        hideOverlay()
        worker.shutdownNow()
        super.onDestroy()
    }

    /**
     * Keep polling independent from accessibility-event bursts. A transient gap while
     * the IME is being recreated must not immediately remove the user's microphone button.
     */
    private fun scanKeyboard() {
        val imeBounds = try {
            findInputMethodBounds()
        } catch (e: Exception) {
            // A transient window-query failure is not proof that the keyboard was closed.
            Log.w(TAG, "Could not query accessibility windows; keeping the last overlay state.", e)
            return
        }

        if (imeBounds != null) {
            lastImeBounds = Rect(imeBounds)
            lastImeSeenAt = SystemClock.uptimeMillis()
            showOverlay(imeBounds)
            return
        }

        val previousBounds = lastImeBounds
        if (recording || isTranscribing) {
            if (previousBounds != null) showOverlay(previousBounds)
            return
        }

        val imeWasSeenRecently = previousBounds != null &&
            SystemClock.uptimeMillis() - lastImeSeenAt <= IME_MISS_GRACE_MS

        if (imeWasSeenRecently) {
            showOverlay(previousBounds!!)
        } else {
            hideOverlay()
        }
    }

    private fun findInputMethodBounds(): Rect? {
        val screenHeight = resources.displayMetrics.heightPixels
        return windows.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .map { window -> Rect().also { window.getBoundsInScreen(it) } }
            .filter { bounds ->
                bounds.width() > dp(80) &&
                    bounds.height() > dp(80) &&
                    bounds.top < screenHeight &&
                    bounds.bottom > 0
            }
            .maxByOrNull { it.height() }
    }

    private fun showOverlay(imeBounds: Rect) {
        val wm = windowManager ?: return
        val bar = overlay ?: createOverlay().also { overlay = it }
        val size = dp(56)
        val y = (imeBounds.top - size - dp(8)).coerceAtLeast(dp(8))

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
            // With END/RIGHT gravity, a negative offset moves the button inward from the edge.
            x = -dp(12)
        }.also { overlayParams = it }

        params.y = y
        params.width = size
        params.height = size

        try {
            if (bar.isAttachedToWindow) {
                wm.updateViewLayout(bar, params)
            } else {
                wm.addView(bar, params)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to display the microphone overlay.", e)
            try {
                if (bar.isAttachedToWindow) wm.removeViewImmediate(bar)
            } catch (_: Exception) {
                // The window may already have been detached by the system.
            }
            overlay = null
            overlayParams = null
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
            if (view.isAttachedToWindow) windowManager?.removeViewImmediate(view)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to remove the microphone overlay cleanly.", e)
        } finally {
            overlay = null
            overlayParams = null
        }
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

        try {
            record.startRecording()
        } catch (e: Exception) {
            record.release()
            setStatus("شروع ضبط ناموفق بود: ${e.message}")
            return
        }

        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            setStatus("میکروفون وارد وضعیت ضبط نشد")
            return
        }

        synchronized(audio) { audio.clear() }
        recorder = record
        recording = true
        micButton?.setImageResource(R.drawable.ic_stop)
        micButton?.contentDescription = "توقف ضبط گفتار"
        setStatus("در حال شنیدن...")

        audioThread = Thread {
            val buffer = ShortArray(1024)
            while (recording) {
                val count = try {
                    record.read(buffer, 0, buffer.size)
                } catch (_: Exception) {
                    -1
                }
                if (count <= 0) break

                val reachedLimit = synchronized(audio) {
                    for (i in 0 until count) {
                        audio.add(buffer[i] / 32768f)
                    }
                    audio.size >= 16_000 * 90
                }
                if (reachedLimit) {
                    main.post { if (recording) stopAndTranscribe() }
                    break
                }
            }
        }.apply {
            name = "AndiVo-AudioCapture"
            start()
        }
    }

    private fun stopAndTranscribe() {
        if (!recording) return
        recording = false
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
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
                    setStatus(
                        if (inserted) "متن درج شد ✓"
                        else "متن آماده بود، اما فیلد فعال قابل ویرایش نیست"
                    )
                }
                synchronized(audio) { audio.clear() }
                scanKeyboard()
            }
        }
    }

    private fun stopRecordingAndDiscard() {
        recording = false
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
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
