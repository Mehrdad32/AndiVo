package ir.mehrdad32.andivo

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class VoiceAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "AndiVoOverlay"
        private const val KEYBOARD_POLL_MS = 500L
        private const val EVENT_SCAN_DELAY_MS = 70L
        private const val IME_MISS_GRACE_MS = 1_200L
        private const val OVERLAY_ANIMATION_MS = 100L
        private const val POSITION_PREFS = "overlay_position"
        private const val POSITION_INITIALIZED = "initialized"
        private const val POSITION_X = "x"
        private const val POSITION_Y = "y"
        private val OVERLAY_LOCK = Any()
        @Volatile private var activeService: VoiceAccessibilityService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var windowManager: WindowManager? = null
    private var overlay: FrameLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayAdded = false
    private var overlayAnimator: ValueAnimator? = null
    private var overlayExiting = false
    private var targetOverlayX = 0
    private var targetOverlayY = 0
    private var micButton: ImageButton? = null
    private var equalizerView: EqualizerView? = null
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
        synchronized(OVERLAY_LOCK) {
            val previous = activeService
            if (previous != null && previous !== this) {
                Log.w(TAG, "Replacing stale accessibility service instance")
                previous.releaseForReplacement()
            }
            activeService = this
        }
        main.removeCallbacks(keyboardPoll)
        main.post(keyboardPoll)
        Log.i(TAG, "Accessibility service connected; this instance owns the overlay")
    }

    private fun releaseForReplacement() {
        main.removeCallbacks(keyboardPoll)
        main.removeCallbacks(eventScan)
        eventScanPending = false
        stopRecordingAndDiscard()
        hideOverlay(animate = false)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        releaseForReplacement()
        synchronized(OVERLAY_LOCK) {
            if (activeService === this) activeService = null
        }
        Log.i(TAG, "Accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!eventScanPending) {
            eventScanPending = true
            main.postDelayed(eventScan, EVENT_SCAN_DELAY_MS)
        }
    }

    override fun onInterrupt() {
        if (activeService !== this) return
        stopRecordingAndDiscard()
        hideOverlay(animate = false)
        Log.w(TAG, "Accessibility service interrupted; overlay removed")
    }

    override fun onDestroy() {
        releaseForReplacement()
        synchronized(OVERLAY_LOCK) {
            if (activeService === this) activeService = null
        }
        worker.shutdownNow()
        Log.i(TAG, "Accessibility service destroyed")
        super.onDestroy()
    }

    /**
     * Keep polling independent from accessibility-event bursts. A transient gap while
     * the IME is being recreated must not immediately remove the user's microphone button.
     */
    private fun scanKeyboard() {
        if (activeService !== this) return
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
        if (activeService !== this) return
        val wm = windowManager ?: return
        val bar = overlay ?: createOverlay().also { overlay = it }
        val size = dp(56)
        val prefs = getSharedPreferences(POSITION_PREFS, MODE_PRIVATE)

        val params = overlayParams ?: WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            if (prefs.getBoolean(POSITION_INITIALIZED, false)) {
                x = prefs.getInt(POSITION_X, dp(12))
                y = prefs.getInt(POSITION_Y, dp(8))
            } else {
                x = dp(12)
                y = (imeBounds.top - size - dp(8)).coerceAtLeast(dp(8))
            }
        }.also {
            overlayParams = it
            persistOverlayPosition()
        }

        params.width = size
        params.height = size
        val maxX = (resources.displayMetrics.widthPixels - size).coerceAtLeast(0)
        val maxY = (resources.displayMetrics.heightPixels - size).coerceAtLeast(0)
        val minY = dp(8).coerceAtMost(maxY)
        val desiredX = if (overlayAdded) targetOverlayX else params.x
        val desiredY = if (overlayAdded) targetOverlayY else params.y
        val boundedX = desiredX.coerceIn(0, maxX)
        val boundedY = desiredY.coerceIn(minY, maxY)
        val wasClamped = boundedX != desiredX || boundedY != desiredY
        targetOverlayX = boundedX
        targetOverlayY = boundedY
        if (wasClamped) {
            params.x = boundedX
            params.y = boundedY
            persistOverlayPosition()
        }

        try {
            if (!overlayAdded) {
                val entry = offscreenPositionForNearestEdge(boundedX, boundedY, size)
                params.x = entry.first
                params.y = entry.second
                bar.alpha = 0f
                wm.addView(bar, params)
                overlayAdded = true
                Log.i(TAG, "Overlay attached; entering from nearest screen edge")
                animateOverlayTo(boundedX, boundedY, removeAtEnd = false)
            } else if (overlayExiting) {
                cancelOverlayAnimation()
                animateOverlayTo(boundedX, boundedY, removeAtEnd = false)
            } else if (overlayAnimator == null) {
                params.x = boundedX
                params.y = boundedY
                wm.updateViewLayout(bar, params)
            }
            // If an entrance animation is already running, let it finish without
            // restarting it on every keyboard poll.
        } catch (e: Exception) {
            Log.e(TAG, "Overlay attach/update failed (trackedAttached=" + overlayAdded +
                ", viewAttached=" + bar.isAttachedToWindow + ")", e)
            if (bar.isAttachedToWindow) overlayAdded = true
            else {
                cancelOverlayAnimation()
                overlayAdded = false
                overlay = null
                overlayParams = null
                micButton = null
                equalizerView = null
            }
        }
    }

    /**
     * Select the nearest physical screen edge. RIGHT/TOP gravity means:
     * x=width moves fully beyond the left edge, x=-size beyond the right;
     * y=-size moves above the top edge, y=height below the bottom.
     * The coordinate parallel to the selected edge stays at the saved position.
     */
    private fun offscreenPositionForNearestEdge(x: Int, y: Int, size: Int): Pair<Int, Int> {
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val centerX = width - size - x + size / 2f
        val centerY = y + size / 2f

        val distances = floatArrayOf(
            centerX,                 // left
            width - centerX,         // right
            centerY,                 // top
            height - centerY         // bottom
        )
        return when (distances.indices.minByOrNull { distances[it] } ?: 0) {
            0 -> width to y
            1 -> -size to y
            2 -> x to -size
            else -> x to height
        }
    }

    private fun cancelOverlayAnimation() {
        val current = overlayAnimator ?: return
        overlayAnimator = null
        overlayExiting = false
        current.cancel()
    }

    private fun animateOverlayTo(targetX: Int, targetY: Int, removeAtEnd: Boolean) {
        val view = overlay ?: return
        val params = overlayParams ?: return
        val wm = windowManager ?: return
        cancelOverlayAnimation()

        val startX = params.x
        val startY = params.y
        val startAlpha = view.alpha
        val endAlpha = if (removeAtEnd) 0f else 1f
        val animator = ValueAnimator.ofFloat(0f, 1f)
        overlayAnimator = animator
        overlayExiting = removeAtEnd
        animator.duration = OVERLAY_ANIMATION_MS
        animator.interpolator = AccelerateDecelerateInterpolator()
        animator.addUpdateListener { animation ->
            if (overlayAnimator !== animator || !overlayAdded) return@addUpdateListener
            val fraction = animation.animatedValue as Float
            params.x = (startX + (targetX - startX) * fraction).toInt()
            params.y = (startY + (targetY - startY) * fraction).toInt()
            view.alpha = startAlpha + (endAlpha - startAlpha) * fraction
            try {
                wm.updateViewLayout(view, params)
            } catch (e: Exception) {
                Log.w(TAG, "Overlay animation frame could not update the window", e)
            }
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false

            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (overlayAnimator !== animator) return
                overlayAnimator = null
                if (removeAtEnd && !cancelled) {
                    removeOverlayNow()
                } else if (!cancelled) {
                    params.x = targetX
                    params.y = targetY
                    view.alpha = 1f
                    overlayExiting = false
                    try {
                        wm.updateViewLayout(view, params)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not finalize overlay entrance position", e)
                    }
                }
            }
        })
        animator.start()
    }

    private fun createOverlay(): FrameLayout {
        val container = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xFF168B62.toInt())
            }
            elevation = dp(8).toFloat()
            contentDescription = "AndiVo voice typing"
            isClickable = true
            setOnClickListener { toggleRecording() }
        }

        micButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            contentDescription = "شروع ضبط گفتار"
            scaleType = android.widget.ImageView.ScaleType.CENTER
            setPadding(0, 0, 0, 0)
            background = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            isClickable = false
            isFocusable = false
        }
        equalizerView = EqualizerView(this).apply {
            visibility = View.GONE
            contentDescription = "نمایش زنده شدت صدای ورودی"
            isFocusable = false
        }
        container.addView(micButton, FrameLayout.LayoutParams(-1, -1))
        container.addView(equalizerView, FrameLayout.LayoutParams(-1, -1))

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var downOffsetX = 0
        var downOffsetY = 0
        var dragging = false
        var ignoredGesture = false

        container.setOnTouchListener { touchedView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ignoredGesture = overlayAnimator != null
                    dragging = false
                    if (!ignoredGesture) {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        downOffsetX = overlayParams?.x ?: 0
                        downOffsetY = overlayParams?.y ?: 0
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (ignoredGesture) return@setOnTouchListener true
                    val deltaX = (event.rawX - downRawX).toInt()
                    val deltaY = (event.rawY - downRawY).toInt()
                    if (!dragging && (abs(deltaX) > touchSlop || abs(deltaY) > touchSlop)) dragging = true
                    if (dragging) {
                        val currentParams = overlayParams
                        val manager = windowManager
                        if (currentParams != null && manager != null) {
                            val maxX = (resources.displayMetrics.widthPixels - currentParams.width).coerceAtLeast(0)
                            val maxY = (resources.displayMetrics.heightPixels - currentParams.height).coerceAtLeast(0)
                            val minY = dp(8).coerceAtMost(maxY)
                            currentParams.x = (downOffsetX - deltaX).coerceIn(0, maxX)
                            currentParams.y = (downOffsetY + deltaY).coerceIn(minY, maxY)
                            targetOverlayX = currentParams.x
                            targetOverlayY = currentParams.y
                            try {
                                manager.updateViewLayout(touchedView, currentParams)
                            } catch (e: Exception) {
                                Log.w(TAG, "Could not move the microphone overlay.", e)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!ignoredGesture) {
                        if (dragging) persistOverlayPosition()
                        else if (overlayAnimator == null) touchedView.performClick()
                    }
                    dragging = false
                    ignoredGesture = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) persistOverlayPosition()
                    dragging = false
                    ignoredGesture = false
                    true
                }
                else -> true
            }
        }
        return container
    }

    private fun persistOverlayPosition() {
        val params = overlayParams ?: return
        getSharedPreferences(POSITION_PREFS, MODE_PRIVATE).edit()
            .putBoolean(POSITION_INITIALIZED, true)
            .putInt(POSITION_X, params.x)
            .putInt(POSITION_Y, params.y)
            .apply()
    }

    private fun renderOverlayState() {
        val recordingNow = recording
        val processingNow = isTranscribing
        equalizerView?.visibility = if (recordingNow) View.VISIBLE else View.GONE
        micButton?.visibility = if (recordingNow) View.GONE else View.VISIBLE
        micButton?.isEnabled = !processingNow
        if (processingNow) {
            micButton?.setImageResource(R.drawable.ic_stop)
            micButton?.contentDescription = "در حال تبدیل گفتار به متن"
            micButton?.alpha = 0.55f
        } else {
            micButton?.setImageResource(R.drawable.ic_mic)
            micButton?.contentDescription = "شروع ضبط گفتار"
            micButton?.alpha = 1f
        }
    }

    private class EqualizerView(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val targets = FloatArray(7) { 0.04f }
        private val current = FloatArray(7) { 0.04f }

        fun setLevels(levels: FloatArray) {
            for (index in targets.indices) {
                targets[index] = levels.getOrElse(index) { 0f }.coerceIn(0f, 1f)
            }
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val barWidth = dp(3.2f)
            val gap = dp(2.5f)
            val totalWidth = targets.size * barWidth + (targets.size - 1) * gap
            val leftStart = (width - totalWidth) / 2f
            val centerY = height / 2f
            val maximumHeight = height * 0.68f
            val minimumHeight = height * 0.13f
            var needsAnotherFrame = false
            for (index in targets.indices) {
                val target = targets[index]
                val previous = current[index]
                val factor = if (target > previous) 0.68f else 0.28f
                val next = previous + (target - previous) * factor
                current[index] = next
                if (abs(target - next) > 0.012f) needsAnotherFrame = true
                val barHeight = minimumHeight + (maximumHeight - minimumHeight) * next
                val left = leftStart + index * (barWidth + gap)
                canvas.drawRoundRect(
                    left, centerY - barHeight / 2f, left + barWidth, centerY + barHeight / 2f,
                    barWidth / 2f, barWidth / 2f, paint
                )
            }
            if (needsAnotherFrame) postInvalidateOnAnimation()
        }

        private fun dp(value: Float): Float = value * resources.displayMetrics.density
    }

    private fun hideOverlay(animate: Boolean = true) {
        val view = overlay
        if (view == null) {
            cancelOverlayAnimation()
            overlayAdded = false
            return
        }
        if (!animate || !overlayAdded) {
            cancelOverlayAnimation()
            removeOverlayNow()
            return
        }
        if (recording || isTranscribing || overlayExiting) return

        val size = overlayParams?.width ?: dp(56)
        val exit = offscreenPositionForNearestEdge(targetOverlayX, targetOverlayY, size)
        Log.i(TAG, "Overlay exiting toward nearest screen edge")
        animateOverlayTo(exit.first, exit.second, removeAtEnd = true)
    }

    private fun removeOverlayNow() {
        cancelOverlayAnimation()
        val view = overlay
        try {
            if (view != null && (overlayAdded || view.isAttachedToWindow)) {
                windowManager?.removeViewImmediate(view)
                Log.i(TAG, "Overlay detached")
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Overlay was already detached", e)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to remove the microphone overlay cleanly", e)
        } finally {
            overlayAdded = false
            overlayExiting = false
            overlay = null
            overlayParams = null
            micButton = null
            equalizerView = null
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
        val recordingPreferences = getSharedPreferences(RecordingSettings.PREFS_NAME, MODE_PRIVATE)
        val autoStopEnabled = recordingPreferences.getBoolean(
            RecordingSettings.KEY_AUTO_STOP_ENABLED,
            false
        )
        val autoStopSilenceMs = recordingPreferences.getInt(
            RecordingSettings.KEY_SILENCE_SECONDS,
            RecordingSettings.DEFAULT_SILENCE_SECONDS
        ).coerceIn(
            RecordingSettings.MIN_SILENCE_SECONDS,
            RecordingSettings.MAX_SILENCE_SECONDS
        ) * 1_000L
        val speechSensitivity = recordingPreferences.getInt(
            RecordingSettings.KEY_SPEECH_SENSITIVITY,
            RecordingSettings.DEFAULT_SPEECH_SENSITIVITY
        ).coerceIn(
            RecordingSettings.MIN_SPEECH_SENSITIVITY,
            RecordingSettings.MAX_SPEECH_SENSITIVITY
        )
        val speechRmsThreshold = RecordingSettings.speechRmsThreshold(speechSensitivity)
        Log.i(TAG, "Speech detection sensitivity=$speechSensitivity, RMS threshold=$speechRmsThreshold")
        recording = true
        renderOverlayState()
        equalizerView?.setLevels(FloatArray(7))
        setStatus(
            if (autoStopEnabled) "در حال شنیدن... توقف خودکار پس از ${autoStopSilenceMs / 1_000L} ثانیه سکوت"
            else "در حال شنیدن..."
        )

        audioThread = Thread {
            val buffer = ShortArray(1024)
            var speechDetected = false
            var lastSpeechAt = 0L
            while (recording) {
                val count = try {
                    record.read(buffer, 0, buffer.size)
                } catch (_: Exception) {
                    -1
                }
                if (count <= 0) break

                // Measure seven live levels directly from this PCM buffer.
                val levels = FloatArray(7)
                var totalSumSquares = 0.0
                for (bar in levels.indices) {
                    val start = bar * count / levels.size
                    val end = ((bar + 1) * count / levels.size).coerceAtLeast(start + 1).coerceAtMost(count)
                    var sumSquares = 0.0
                    var peak = 0f
                    var samples = 0
                    for (sampleIndex in start until end) {
                        val sample = buffer[sampleIndex] / 32768f
                        sumSquares += sample * sample
                        totalSumSquares += sample * sample
                        peak = max(peak, abs(sample))
                        samples++
                    }
                    val rms = if (samples > 0) sqrt(sumSquares / samples).toFloat() else 0f
                    levels[bar] = max(rms * 5.0f, peak * 0.82f).coerceIn(0.035f, 1f)
                }
                main.post { if (recording) equalizerView?.setLevels(levels) }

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

                if (autoStopEnabled) {
                    val now = SystemClock.elapsedRealtime()
                    val bufferRms = sqrt(totalSumSquares / count).toFloat()
                    if (bufferRms >= speechRmsThreshold) {
                        if (!speechDetected) {
                            Log.i(TAG, "Speech activity detected; silence auto-stop timer started")
                        }
                        speechDetected = true
                        lastSpeechAt = now
                    } else if (speechDetected && now - lastSpeechAt >= autoStopSilenceMs) {
                        Log.i(TAG, "Silence auto-stop triggered after ${autoStopSilenceMs / 1_000L} seconds")
                        main.post { if (recording) stopAndTranscribe() }
                        break
                    }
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
        setStatus("در حال تبدیل گفتار به متن...")

        val captured = synchronized(audio) { audio.toFloatArray() }
        val focusedTarget = captureFocusedInput()
        isTranscribing = true
        renderOverlayState()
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
                try {
                    if (activeService !== this) return@post
                    isTranscribing = false
                    renderOverlayState()

                    if (result.startsWith("ERROR:")) {
                        Log.e(TAG, "Transcription failed: " + result.removePrefix("ERROR:"))
                        setStatus(result.removePrefix("ERROR:"))
                    } else if (result.isBlank()) {
                        Log.w(TAG, "Transcription returned an empty result")
                        setStatus("متنی تشخیص داده نشد")
                    } else {
                        val inserted = insertAtFocusedField(result, focusedTarget)
                        Log.i(TAG, "Transcription completed: chars=" + result.length + ", inserted=" + inserted)
                        setStatus(
                            if (inserted) "متن درج شد ✓"
                            else "متن آماده بود، اما فیلد فعال قابل ویرایش نیست"
                        )
                    }
                    scanKeyboard()
                } finally {
                    focusedTarget?.recycle()
                    synchronized(audio) { audio.clear() }
                }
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

    private fun captureFocusedInput(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: run {
            Log.w(TAG, "No active window while capturing input focus")
            return null
        }
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null) Log.w(TAG, "No focused input node at stop-recording time")
        else Log.i(TAG, "Captured focused input: editable=" + node.isEditable +
            ", password=" + node.isPassword + ", class=" + node.className)
        root.recycle()
        return node
    }

    private fun insertAtFocusedField(
        transcript: String,
        capturedNode: AccessibilityNodeInfo?
    ): Boolean {
        val node = try {
            if (capturedNode != null && capturedNode.refresh() && capturedNode.isEditable && !capturedNode.isPassword) {
                capturedNode
            } else {
                val root = rootInActiveWindow
                val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                root?.recycle()
                focused
            }
        } catch (e: Exception) {
            Log.w(TAG, "Captured input node became unavailable; resolving current focus", e)
            val root = rootInActiveWindow
            val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            root?.recycle()
            focused
        } ?: run {
            Log.w(TAG, "No editable focused input node available for insertion")
            return false
        }
        if (!node.isEditable || node.isPassword) {
            Log.w(TAG, "Focused node rejected: editable=" + node.isEditable + ", password=" + node.isPassword)
            if (node !== capturedNode) node.recycle()
            return false
        }

        val reportedText = node.text?.toString().orEmpty()
        val hintText = node.hintText?.toString().orEmpty()
        val hintPrefixLength = if (
            hintText.isNotEmpty() && reportedText.startsWith(hintText)
        ) {
            hintText.length
        } else {
            0
        }
        val isShowingPlaceholder = node.isShowingHintText || hintPrefixLength > 0
        val old = when {
            hintPrefixLength > 0 -> reportedText.substring(hintPrefixLength)
            node.isShowingHintText -> ""
            else -> reportedText
        }

        // Some editors expose the hint and the newly inserted text as one value.
        // Remove only the metadata-confirmed hint prefix and translate selection
        // offsets to the resulting text so existing user content stays intact.
        val rawStart = node.textSelectionStart.takeIf { it >= 0 }
            ?: reportedText.length
        val rawEnd = node.textSelectionEnd.takeIf { it >= 0 } ?: rawStart
        val start = if (hintPrefixLength > 0) {
            (rawStart - hintPrefixLength).coerceIn(0, old.length)
        } else if (node.isShowingHintText) {
            0
        } else {
            rawStart.coerceIn(0, old.length)
        }
        val end = if (hintPrefixLength > 0) {
            (rawEnd - hintPrefixLength).coerceIn(0, old.length)
        } else if (node.isShowingHintText) {
            0
        } else {
            rawEnd.coerceIn(0, old.length)
        }
        if (isShowingPlaceholder) {
            Log.i(TAG, "Ignoring placeholder metadata in focused input; hintVisible=" +
                node.isShowingHintText + ", hintPrefixLength=" + hintPrefixLength + ", " +
                "reportedLength=" + reportedText.length + ", contentLength=" + old.length)
        }
        val left = old.substring(0, start.coerceIn(0, old.length))
        val right = old.substring(end.coerceIn(0, old.length))
        val combined = left + transcript + right
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        val changed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        Log.i(TAG, "ACTION_SET_TEXT returned " + changed)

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
        if (node !== capturedNode) node.recycle()
        return changed
    }

    private fun setStatus(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
