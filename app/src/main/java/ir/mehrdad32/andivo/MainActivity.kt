package ir.mehrdad32.andivo

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import androidx.activity.ComponentActivity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status.text = if (granted) "مجوز میکروفون فعال شد." else "برای ضبط صدا باید مجوز میکروفون را بدهی."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) refreshStatus()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "AndiVo"
            textSize = 30f
            setTextColor(0xFF172033.toInt())
        })
        root.addView(TextView(this).apply {
            text = "تبدیل گفتار فارسی و انگلیسی به متن، کاملاً آفلاین"
            textSize = 16f
            setPadding(0, dp(8), 0, dp(22))
        })
        status = TextView(this).apply { textSize = 14f; setPadding(0, 0, 0, dp(12)) }
        root.addView(status)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(5)))
        addRecordingSettings(root)
        root.addView(actionButton("۱. اعطای مجوز میکروفون") {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        })
        root.addView(actionButton("۲. دانلود مدل‌های آفلاین (حدود ۳۵ مگابایت)") {
            downloadModels()
        })
        root.addView(actionButton("۳. فعال‌سازی AndiVo در Accessibility") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(TextView(this).apply {
            text = "بعد از دانلود مدل و فعال‌سازی سرویس، به هر برنامه‌ای برو، یک فیلد متنی را انتخاب کن و دکمه میکروفون AndiVo را بالای کیبورد بزن. برای حفظ حریم خصوصی، صدا فقط روی دستگاه پردازش می‌شود."
            textSize = 13f
            setPadding(0, dp(20), 0, 0)
        })
        setContentView(root)
        refreshStatus()
    }

    private fun addRecordingSettings(root: LinearLayout) {
        val preferences = getSharedPreferences(RecordingSettings.PREFS_NAME, MODE_PRIVATE)
        val enabled = preferences.getBoolean(RecordingSettings.KEY_AUTO_STOP_ENABLED, false)
        val initialSeconds = preferences.getInt(
            RecordingSettings.KEY_SILENCE_SECONDS,
            RecordingSettings.DEFAULT_SILENCE_SECONDS
        ).coerceIn(RecordingSettings.MIN_SILENCE_SECONDS, RecordingSettings.MAX_SILENCE_SECONDS)

        root.addView(TextView(this).apply {
            text = "تنظیمات ضبط"
            textSize = 18f
            setTextColor(0xFF172033.toInt())
            setPadding(0, dp(18), 0, dp(8))
        })

        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        toggleRow.addView(TextView(this).apply {
            text = "توقف خودکار پس از سکوت"
            textSize = 15f
        }, LinearLayout.LayoutParams(0, -2, 1f))

        val autoStopSwitch = Switch(this).apply {
            isChecked = enabled
            contentDescription = "فعال‌سازی توقف خودکار پس از سکوت"
        }
        toggleRow.addView(autoStopSwitch)
        root.addView(toggleRow)

        val durationLabel = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(8), 0, 0)
        }
        val durationSeekBar = SeekBar(this).apply {
            max = RecordingSettings.MAX_SILENCE_SECONDS - RecordingSettings.MIN_SILENCE_SECONDS
            progress = initialSeconds - RecordingSettings.MIN_SILENCE_SECONDS
            isEnabled = enabled
        }

        fun updateDurationLabel(seconds: Int) {
            val digits = seconds.toString().map { "۰۱۲۳۴۵۶۷۸۹"[it.digitToInt()] }.joinToString("")
            durationLabel.text = "مدت سکوت: $digits ثانیه"
        }

        updateDurationLabel(initialSeconds)
        root.addView(durationLabel)
        root.addView(durationSeekBar, LinearLayout.LayoutParams(-1, dp(36)))
        root.addView(TextView(this).apply {
            text = "بعد از تشخیص اولین گفتار، با ادامهٔ سکوت ضبط متوقف می‌شود. تنظیمات برای ضبط بعدی اعمال می‌شوند."
            textSize = 12f
            setTextColor(0xFF667085.toInt())
            setPadding(0, 0, 0, dp(8))
        })

        autoStopSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.edit()
                .putBoolean(RecordingSettings.KEY_AUTO_STOP_ENABLED, checked)
                .apply()
            durationSeekBar.isEnabled = checked
        }

        durationSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val seconds = progress + RecordingSettings.MIN_SILENCE_SECONDS
                updateDurationLabel(seconds)
                if (fromUser) {
                    preferences.edit()
                        .putInt(RecordingSettings.KEY_SILENCE_SECONDS, seconds)
                        .apply()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val initialSensitivity = preferences.getInt(
            RecordingSettings.KEY_SPEECH_SENSITIVITY,
            RecordingSettings.DEFAULT_SPEECH_SENSITIVITY
        ).coerceIn(
            RecordingSettings.MIN_SPEECH_SENSITIVITY,
            RecordingSettings.MAX_SPEECH_SENSITIVITY
        )
        val sensitivityLabel = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, 0)
        }
        val sensitivitySeekBar = SeekBar(this).apply {
            max = RecordingSettings.MAX_SPEECH_SENSITIVITY - RecordingSettings.MIN_SPEECH_SENSITIVITY
            progress = initialSensitivity - RecordingSettings.MIN_SPEECH_SENSITIVITY
        }
        fun updateSensitivityLabel(sensitivity: Int) {
            val digits = sensitivity.toString().map { "۰۱۲۳۴۵۶۷۸۹"[it.digitToInt()] }.joinToString("")
            sensitivityLabel.text = "حساسیت تشخیص گفتار: $digits از ۱۰"
        }
        updateSensitivityLabel(initialSensitivity)
        root.addView(sensitivityLabel)
        root.addView(sensitivitySeekBar, LinearLayout.LayoutParams(-1, dp(36)))
        root.addView(TextView(this).apply {
            text = "حساسیت بیشتر، صداهای ضعیف‌تر را هم گفتار تشخیص می‌دهد؛ در محیط‌های پرسروصدا مقدار کمتر را امتحان کن."
            textSize = 12f
            setTextColor(0xFF667085.toInt())
            setPadding(0, 0, 0, dp(8))
        })
        sensitivitySeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sensitivity = progress + RecordingSettings.MIN_SPEECH_SENSITIVITY
                updateSensitivityLabel(sensitivity)
                if (fromUser) {
                    preferences.edit()
                        .putInt(RecordingSettings.KEY_SPEECH_SENSITIVITY, sensitivity)
                        .apply()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun actionButton(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }

    private fun downloadModels() {
        progress.visibility = View.VISIBLE
        status.text = "آماده‌سازی دانلود..."
        worker.execute {
            try {
                ModelManager.download(this) { message ->
                    runOnUiThread { status.text = message }
                }
                runOnUiThread {
                    progress.visibility = View.GONE
                    status.text = "مدل‌ها آماده‌اند. اکنون سرویس Accessibility را فعال کن."
                }
            } catch (e: Exception) {
                runOnUiThread {
                    progress.visibility = View.GONE
                    status.text = "خطا در دانلود: ${e.message}"
                }
            }
        }
    }

    private fun refreshStatus() {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val enabled = isAccessibilityEnabled()
        val models = ModelManager.isReady(this)
        status.text = "وضعیت: میکروفون ${if (mic) "✓" else "✗"}  |  مدل‌ها ${if (models) "✓" else "✗"}  |  سرویس ${if (enabled) "✓" else "✗"}"
    }

    private fun isAccessibilityEnabled(): Boolean {
        val manager = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name == VoiceAccessibilityService::class.java.name }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
