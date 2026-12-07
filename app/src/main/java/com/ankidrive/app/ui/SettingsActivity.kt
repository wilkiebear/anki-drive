package com.ankidrive.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.session.MediaControllerCompat
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ankidrive.app.AnkiDriveApp
import com.ankidrive.app.R
import com.ankidrive.app.databinding.ActivitySettingsBinding
import com.ankidrive.app.service.AnkiDriveService
import com.ankidrive.app.session.AppPrefs
import com.ankidrive.app.session.SessionStateStore
import java.util.Locale

/** Speech, review and diagnostics settings, kept off the main screen so the card has room. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPrefs

    // Only needed for "Preview voices", which speaks through the service like a real card.
    private lateinit var mediaBrowser: MediaBrowserCompat
    private var controller: MediaControllerCompat? = null

    private val connectionCallback = object : MediaBrowserCompat.ConnectionCallback() {
        override fun onConnected() {
            controller = try {
                MediaControllerCompat(this@SettingsActivity, mediaBrowser.sessionToken)
            } catch (t: Throwable) {
                AnkiDriveApp.saveError(this@SettingsActivity, "SettingsControllerInit", t)
                null
            }
        }

        override fun onConnectionSuspended() {
            controller = null
        }

        override fun onConnectionFailed() {
            controller = null
        }
    }

    /** Used only to list installed voices; speech itself goes through the service. */
    private var voiceListTts: TextToSpeech? = null

    /** Voice names in spinner order; index 0 of each spinner is the "automatic" option (""). */
    private var voiceNames: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }

        prefs = AppPrefs(this)
        mediaBrowser = MediaBrowserCompat(
            this,
            ComponentName(this, AnkiDriveService::class.java),
            connectionCallback,
            null
        )

        setupSpeechControls()
        setupReviewControls()
        setupErrorLog()
    }

    override fun onStart() {
        super.onStart()
        if (!mediaBrowser.isConnected) {
            try {
                mediaBrowser.connect()
            } catch (_: IllegalStateException) {
                // Already connecting.
            } catch (t: Throwable) {
                AnkiDriveApp.saveError(this, "SettingsBrowserConnect", t)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOn(prefs.keepScreenOn)
        renderErrorLog()
    }

    override fun onStop() {
        controller = null
        try {
            mediaBrowser.disconnect()
        } catch (_: Throwable) {
        }
        super.onStop()
    }

    override fun onDestroy() {
        try {
            voiceListTts?.shutdown()
        } catch (_: Throwable) {
        }
        voiceListTts = null
        super.onDestroy()
    }

    // ---- Speech ----------------------------------------------------------------------------

    private fun setupSpeechControls() {
        binding.sliderSpeed.value = (Math.round(prefs.ttsSpeed * 20f) / 20f).coerceIn(0.7f, 1.5f)
        binding.tvSpeedValue.text = String.format(Locale.US, "%.2fx", prefs.ttsSpeed)
        binding.sliderSpeed.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                prefs.ttsSpeed = value
                binding.tvSpeedValue.text = String.format(Locale.US, "%.2fx", value)
                pushSettingsToStore()
            }
        }

        binding.switchBracketVoice.isChecked = prefs.bracketVoice
        binding.switchBracketVoice.setOnCheckedChangeListener { _, isChecked ->
            prefs.bracketVoice = isChecked
            applyBracketPickerEnabled(isChecked)
        }

        showBracketPitch(roundPitch(prefs.bracketPitch))
        binding.sliderBracketPitch.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                val pitch = roundPitch(value)
                prefs.bracketPitch = pitch
                binding.tvBracketPitchValue.text = formatPitch(pitch)
            }
        }
        binding.tvBracketPitchValue.setOnClickListener { showBracketPitchDialog() }
        binding.tvBracketPitchLabel.setOnClickListener { showBracketPitchDialog() }

        binding.btnPreviewVoices.setOnClickListener { previewVoices() }

        setupVoicePickers()
    }

    /** Pitch to 2 decimal places, within range: the slider's step is 0.01 and rejects other values. */
    private fun roundPitch(value: Float): Float =
        (Math.round(value * 100f) / 100f).coerceIn(AppPrefs.MIN_BRACKET_PITCH, AppPrefs.MAX_BRACKET_PITCH)

    private fun formatPitch(value: Float) = String.format(Locale.US, "%.2f", value)

    private fun showBracketPitch(pitch: Float) {
        binding.sliderBracketPitch.value = pitch
        binding.tvBracketPitchValue.text = formatPitch(pitch)
    }

    /** Type an exact bracket pitch instead of dragging the slider. */
    private fun showBracketPitchDialog() {
        if (!binding.sliderBracketPitch.isEnabled) return
        val min = formatPitch(AppPrefs.MIN_BRACKET_PITCH)
        val max = formatPitch(AppPrefs.MAX_BRACKET_PITCH)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(formatPitch(roundPitch(prefs.bracketPitch)))
            selectAll()
            hint = "$min – $max"
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.bracket_pitch_label)
            .setMessage("Enter a value from $min to $max (1.00 = same as normal speech).")
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            // Validate before closing, so a bad entry can be corrected in place.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                // Accept a comma decimal separator too.
                val typed = input.text.toString().trim().replace(',', '.').toFloatOrNull()
                if (typed == null || typed < AppPrefs.MIN_BRACKET_PITCH - 0.0001f ||
                    typed > AppPrefs.MAX_BRACKET_PITCH + 0.0001f
                ) {
                    input.error = "Enter a number from $min to $max"
                    return@setOnClickListener
                }
                val pitch = roundPitch(typed)
                prefs.bracketPitch = pitch
                showBracketPitch(pitch)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun previewVoices() {
        val c = controller
        if (c == null) {
            Toast.makeText(this, "Connecting to Anki Drive service… try again in a moment.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            c.transportControls.sendCustomAction(AnkiDriveService.ACTION_PREVIEW_VOICES, null)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "PreviewVoices", t)
        }
    }

    private fun setupVoicePickers() {
        binding.spinnerNormalVoice.isEnabled = false
        binding.spinnerBracketVoice.isEnabled = false
        setVoiceSpinnerItems(listOf("Loading voices…"), listOf("Loading voices…"))
        applyBracketPickerEnabled(prefs.bracketVoice)

        try {
            var created: TextToSpeech? = null
            created = TextToSpeech(applicationContext) { status ->
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (status == TextToSpeech.SUCCESS) {
                        populateVoicePickers(created)
                    } else {
                        setVoiceSpinnerItems(listOf("Default"), listOf("Same as normal voice"))
                    }
                }
            }
            voiceListTts = created
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "VoiceListInit", t)
        }
    }

    private fun populateVoicePickers(engine: TextToSpeech?) {
        val voices = try {
            engine?.voices.orEmpty()
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "VoiceList", t)
            emptySet()
        }
        // Card text is English; show installed English voices, offline ones first.
        val usable = voices
            .filter { it.locale.language == "en" }
            .filterNot { it.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true }
            .sortedWith(
                compareBy<android.speech.tts.Voice>(
                    { it.locale.displayName },
                    { it.isNetworkConnectionRequired },
                    { VoiceNaming.shortName(it.name) }
                )
            )
        voiceNames = usable.map { it.name }
        val labels = usable.map {
            VoiceNaming.label(it.locale.displayName, it.name, it.isNetworkConnectionRequired)
        }
        setVoiceSpinnerItems(listOf("Default") + labels, listOf("Same as normal voice") + labels)

        binding.spinnerNormalVoice.setSelection(indexForVoice(prefs.normalVoiceName), false)
        binding.spinnerBracketVoice.setSelection(indexForVoice(prefs.bracketVoiceName), false)
        binding.spinnerNormalVoice.isEnabled = true
        applyBracketPickerEnabled(prefs.bracketVoice)

        binding.spinnerNormalVoice.onItemSelectedListener = voiceListener { name -> prefs.normalVoiceName = name }
        binding.spinnerBracketVoice.onItemSelectedListener = voiceListener { name -> prefs.bracketVoiceName = name }

        // Shut the listing engine down; it's not needed after this.
        try {
            engine?.shutdown()
        } catch (_: Throwable) {
        }
        if (voiceListTts === engine) voiceListTts = null
    }

    /** 0 = automatic option; a saved voice that's no longer installed also falls back to 0. */
    private fun indexForVoice(name: String): Int {
        if (name.isBlank()) return 0
        val i = voiceNames.indexOf(name)
        return if (i >= 0) i + 1 else 0
    }

    private fun voiceListener(save: (String) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            save(if (position <= 0) "" else voiceNames.getOrNull(position - 1) ?: "")
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    private fun setVoiceSpinnerItems(normal: List<String>, bracket: List<String>) {
        fun adapter(items: List<String>) =
            ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        binding.spinnerNormalVoice.adapter = adapter(normal)
        binding.spinnerBracketVoice.adapter = adapter(bracket)
    }

    private fun applyBracketPickerEnabled(enabled: Boolean) {
        binding.spinnerBracketVoice.isEnabled = enabled && voiceNames.isNotEmpty()
        binding.tvBracketVoiceLabel.alpha = if (enabled) 1f else 0.5f
        binding.sliderBracketPitch.isEnabled = enabled
        binding.tvBracketPitchLabel.alpha = if (enabled) 1f else 0.5f
        binding.tvBracketPitchValue.isEnabled = enabled
        binding.tvBracketPitchValue.alpha = if (enabled) 1f else 0.5f
    }

    // ---- Review ----------------------------------------------------------------------------

    private fun setupReviewControls() {
        binding.switchSkipMedia.isChecked = prefs.skipImagesMathJax
        binding.switchSkipMedia.setOnCheckedChangeListener { _, isChecked ->
            prefs.skipImagesMathJax = isChecked
            pushSettingsToStore()
        }

        binding.switchKeepScreenOn.isChecked = prefs.keepScreenOn
        binding.switchKeepScreenOn.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenOn = isChecked
            applyKeepScreenOn(isChecked)
            pushSettingsToStore()
        }
    }

    private fun applyKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Settings live in SharedPreferences (read by the service at use time); mirror them into the
     *  in-process state store so the UI and service agree immediately. */
    private fun pushSettingsToStore() {
        SessionStateStore.update {
            it.copy(
                ttsSpeed = prefs.ttsSpeed,
                skipImagesMathJax = prefs.skipImagesMathJax,
                keepScreenOn = prefs.keepScreenOn
            )
        }
    }

    // ---- Error log -------------------------------------------------------------------------

    private fun setupErrorLog() {
        binding.tvErrorLog.setOnClickListener {
            // Tap to expand / collapse the full log.
            val expanded = binding.tvErrorLog.maxLines == Int.MAX_VALUE
            binding.tvErrorLog.maxLines = if (expanded) COLLAPSED_LOG_LINES else Int.MAX_VALUE
        }
        binding.btnCopyError.setOnClickListener {
            val log = AnkiDriveApp.getLastCrash(this)
            if (log.isNullOrBlank()) return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AnkiDrive Error", log))
            Toast.makeText(this, "Error log copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        binding.btnClearError.setOnClickListener {
            AnkiDriveApp.clearLastCrash(this)
            renderErrorLog()
            Toast.makeText(this, "Error log cleared", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderErrorLog() {
        val log = AnkiDriveApp.getLastCrash(this)
        val hasLog = !log.isNullOrBlank()
        binding.tvErrorLog.text = if (hasLog) log else getString(R.string.error_log_empty)
        binding.btnCopyError.isEnabled = hasLog
        binding.btnClearError.isEnabled = hasLog
    }

    private companion object {
        const val COLLAPSED_LOG_LINES = 12
    }
}
