package com.ankidrive.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.session.MediaControllerCompat
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ankidrive.app.AnkiDriveApp
import com.ankidrive.app.anki.AnkiContract
import com.ankidrive.app.anki.AnkiRepository
import com.ankidrive.app.anki.DeckInfo
import com.ankidrive.app.databinding.ActivityMainBinding
import com.ankidrive.app.service.AnkiDriveService
import com.ankidrive.app.session.AppPrefs
import com.ankidrive.app.session.CardSide
import com.ankidrive.app.session.DriveSessionState
import com.ankidrive.app.session.SessionStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: AnkiRepository
    private lateinit var prefs: AppPrefs

    private var decks: List<DeckInfo> = emptyList()
    private var selectedDeck: DeckInfo? = null
    private var deckLoadJob: Job? = null

    // The UI drives the session through the MediaSession, exactly like Android Auto does. The
    // service deliberately accepts no private command intents (it's exported, so any app could
    // send them); MediaBrowser connections are restricted to this app and known media surfaces.
    private lateinit var mediaBrowser: MediaBrowserCompat
    private var controller: MediaControllerCompat? = null

    private val connectionCallback = object : MediaBrowserCompat.ConnectionCallback() {
        override fun onConnected() {
            controller = try {
                MediaControllerCompat(this@MainActivity, mediaBrowser.sessionToken)
            } catch (t: Throwable) {
                AnkiDriveApp.saveError(this@MainActivity, "MediaControllerInit", t)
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

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshStatusAndDecks()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = AnkiRepository(this)
        prefs = AppPrefs(this)
        mediaBrowser = MediaBrowserCompat(
            this,
            ComponentName(this, AnkiDriveService::class.java),
            connectionCallback,
            null
        )

        setupSettingsControls()
        setupActionButtons()
        observeSessionState()
        requestStartupPermissionsIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        connectToService()
    }

    override fun onStop() {
        controller = null
        try {
            mediaBrowser.disconnect()
        } catch (_: Throwable) {
        }
        super.onStop()
    }

    private fun connectToService() {
        if (mediaBrowser.isConnected) return
        try {
            mediaBrowser.connect()
        } catch (_: IllegalStateException) {
            // Already connecting.
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "MediaBrowserConnect", t)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatusAndDecks()
        showSavedCrashIfAny()
    }

    private fun showSavedCrashIfAny() {
        val crash = AnkiDriveApp.getLastCrash(this)
        if (!crash.isNullOrBlank()) {
            val preview = crash.lineSequence().take(4).joinToString("\n")
            binding.tvStatusBanner.text = "Last error:\n$preview"
            binding.btnCopyError.visibility = View.VISIBLE
        } else {
            binding.btnCopyError.visibility = View.GONE
        }
    }

    private fun requestStartupPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (!repository.hasPermission()) {
            needed.add(AnkiContract.PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun setupSettingsControls() {
        binding.sliderSpeed.value = prefs.ttsSpeed
        binding.tvSpeedValue.text = String.format("%.2fx", prefs.ttsSpeed)
        binding.sliderSpeed.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                prefs.ttsSpeed = value
                binding.tvSpeedValue.text = String.format("%.2fx", value)
                pushSettingsToStore()
            }
        }

        binding.switchSkipMedia.isChecked = prefs.skipImagesMathJax
        binding.switchSkipMedia.setOnCheckedChangeListener { _, isChecked ->
            prefs.skipImagesMathJax = isChecked
            pushSettingsToStore()
        }

        binding.switchKeepScreenOn.isChecked = prefs.keepScreenOn
        applyKeepScreenOn(prefs.keepScreenOn)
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

    private fun setupActionButtons() {
        binding.btnGrantPermission.setOnClickListener {
            permissionLauncher.launch(arrayOf(AnkiContract.PERMISSION))
        }

        binding.btnCopyError.setOnClickListener {
            val crash = AnkiDriveApp.getLastCrash(this) ?: SessionStateStore.state.value.lastError
            if (!crash.isNullOrBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AnkiDrive Error", crash))
                Toast.makeText(this, "Error log copied to clipboard (long-press to clear)", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnCopyError.setOnLongClickListener {
            AnkiDriveApp.clearLastCrash(this)
            binding.btnCopyError.visibility = View.GONE
            refreshStatusAndDecks()
            Toast.makeText(this, "Cleared saved crash log", Toast.LENGTH_SHORT).show()
            true
        }

        binding.btnRefreshDecks.setOnClickListener {
            refreshStatusAndDecks()
        }

        binding.btnStartSession.setOnClickListener {
            try {
                val deck = selectedDeck ?: return@setOnClickListener
                // Don't clear the error log here: restarting after a crash would erase the evidence.
                // (Long-press "Copy error" clears it.)
                withTransport { it.playFromMediaId("${AnkiDriveService.DECK_PREFIX}${deck.id}", null) }
            } catch (t: Throwable) {
                AnkiDriveApp.saveError(this, "StartButton", t)
                binding.tvStatusBanner.text = "Start failed: ${t.javaClass.simpleName}: ${t.message}"
                binding.btnCopyError.visibility = View.VISIBLE
            }
        }

        binding.btnShowAnswer.setOnClickListener {
            sendCustomAction(AnkiDriveService.ACTION_FLIP)
        }

        binding.btnAgain.setOnClickListener { sendGrade(AnkiContract.EASE_AGAIN) }
        binding.btnHard.setOnClickListener { sendGrade(AnkiContract.EASE_HARD) }
        binding.btnGood.setOnClickListener { sendGrade(AnkiContract.EASE_GOOD) }
        binding.btnEasy.setOnClickListener { sendGrade(AnkiContract.EASE_EASY) }

        binding.btnReplay.setOnClickListener { sendCustomAction(AnkiDriveService.ACTION_REPLAY) }
        binding.btnSkip.setOnClickListener { sendCustomAction(AnkiDriveService.ACTION_SKIP) }
        binding.btnBury.setOnClickListener { sendCustomAction(AnkiDriveService.ACTION_BURY) }
        binding.btnPauseStop.setOnClickListener {
            val st = SessionStateStore.state.value
            if (st.isPaused) {
                // Play resumes the paused card (or reloads the deck if there is none).
                withTransport { it.play() }
            } else {
                sendCustomAction(AnkiDriveService.ACTION_STOP_SESSION)
            }
        }

        binding.spinnerDecks.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position in decks.indices) {
                    selectedDeck = decks[position]
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun refreshStatusAndDecks() {
        if (!repository.isAnkiDroidInstalled()) {
            binding.tvStatusBanner.text = "AnkiDroid is not installed on this device."
            binding.btnGrantPermission.visibility = View.GONE
            return
        }
        if (!repository.hasPermission()) {
            binding.tvStatusBanner.text =
                "Permission needed: tap below to grant AnkiDroid database access, and ensure 'Enable AnkiDroid API' is ON in AnkiDroid > Settings > Advanced."
            binding.btnGrantPermission.visibility = View.VISIBLE
            return
        }

        binding.btnGrantPermission.visibility = View.GONE
        if (AnkiDriveApp.getLastCrash(this).isNullOrBlank()) {
            binding.tvStatusBanner.text = "Connected to AnkiDroid API. Ready for Android Auto or phone review."
        }

        deckLoadJob?.cancel()
        deckLoadJob = lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { repository.getDecks() }
            res.onSuccess { list ->
                decks = list
                val labels = list.map { it.displayLabel() }
                val adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_spinner_item,
                    labels
                ).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                binding.spinnerDecks.adapter = adapter

                val lastId = prefs.lastDeckId
                val idx = list.indexOfFirst { it.id == lastId }
                    .takeIf { it >= 0 }
                    ?: list.indexOfFirst { it.name.contains("ANZCA", ignoreCase = true) && it.totalDue > 0 }
                        .takeIf { it >= 0 }
                    ?: 0
                if (list.isNotEmpty()) {
                    binding.spinnerDecks.setSelection(idx)
                    selectedDeck = list[idx]
                }
                binding.btnStartSession.isEnabled = list.isNotEmpty()
            }.onFailure { err ->
                binding.tvStatusBanner.text = err.message ?: "Could not load decks from AnkiDroid."
                binding.btnStartSession.isEnabled = false
            }
        }
    }

    private fun observeSessionState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SessionStateStore.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: DriveSessionState) {
        try {
            if (state.lastError != null) {
                binding.tvStatusBanner.text = state.lastError
                if (!AnkiDriveApp.getLastCrash(this).isNullOrBlank()) {
                    binding.btnCopyError.visibility = View.VISIBLE
                }
            }

            binding.tvSessionStats.text = "Reviewed: ${state.reviewedCount} | Skipped: ${state.skippedCount}"
            binding.tvDeckProgress.text = if (state.deckName.isNotBlank()) {
                "${state.deckName} • ${state.statusMessage}"
            } else {
                state.statusMessage
            }

            val card = state.currentCard
            if (card == null) {
                binding.tvCardSideBadge.text = if (state.isActive) "LOADING" else "IDLE"
                binding.tvQuestionText.text = state.statusMessage
                binding.dividerAnswer.visibility = View.GONE
                binding.tvAnswerText.visibility = View.GONE
                binding.btnShowAnswer.visibility = View.VISIBLE
                binding.btnShowAnswer.isEnabled = false
                binding.layoutGradeButtons.visibility = View.GONE
                setUtilityButtonsEnabled(false)
                return
            }

            setUtilityButtonsEnabled(true)
            binding.btnPauseStop.text = if (state.isPaused) "Resume" else "Pause"

            binding.tvQuestionText.text = card.questionDisplay
            if (state.side == CardSide.QUESTION) {
                binding.tvCardSideBadge.text = if (state.isPaused) "PAUSED (Q)" else "QUESTION"
                binding.dividerAnswer.visibility = View.VISIBLE
                binding.tvAnswerText.visibility = View.VISIBLE
                binding.tvAnswerText.text = "Tap 'Show Answer' or press Next / Play on steering wheel."
                binding.btnShowAnswer.visibility = View.VISIBLE
                binding.btnShowAnswer.isEnabled = true
                binding.layoutGradeButtons.visibility = View.GONE
            } else {
                binding.tvCardSideBadge.text = if (state.isPaused) "PAUSED (A)" else "ANSWER"
                binding.dividerAnswer.visibility = View.VISIBLE
                binding.tvAnswerText.visibility = View.VISIBLE
                binding.tvAnswerText.text = card.answerDisplay
                binding.btnShowAnswer.visibility = View.GONE
                binding.layoutGradeButtons.visibility = View.VISIBLE

                binding.btnHard.visibility = if (card.buttonCount >= 3) View.VISIBLE else View.GONE
                binding.btnEasy.visibility = if (card.buttonCount >= 4) View.VISIBLE else View.GONE
            }
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "RenderState", t)
            binding.tvStatusBanner.text = "UI error: ${t.javaClass.simpleName}: ${t.message}"
            binding.btnCopyError.visibility = View.VISIBLE
        }
    }

    private fun setUtilityButtonsEnabled(enabled: Boolean) {
        binding.btnReplay.isEnabled = enabled
        binding.btnSkip.isEnabled = enabled
        binding.btnBury.isEnabled = enabled
        binding.btnPauseStop.isEnabled = enabled
    }

    private fun sendGrade(ease: Int) {
        sendCustomAction(
            AnkiDriveService.ACTION_GRADE,
            Bundle().apply { putInt(AnkiDriveService.EXTRA_EASE, ease) }
        )
    }

    private fun sendCustomAction(action: String, extras: Bundle? = null) {
        withTransport { it.sendCustomAction(action, extras) }
    }

    /** Runs [block] against the session's transport controls; never lets a failure crash the UI. */
    private fun withTransport(block: (MediaControllerCompat.TransportControls) -> Unit) {
        val c = controller
        if (c == null) {
            connectToService()
            Toast.makeText(this, "Connecting to Anki Drive service… try again in a moment.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            block(c.transportControls)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "TransportControl", t)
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val state = SessionStateStore.state.value
        if (!state.isActive || state.currentCard == null) {
            return super.onKeyDown(keyCode, event)
        }
        when (keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER -> {
                if (state.side == CardSide.QUESTION) {
                    sendCustomAction(AnkiDriveService.ACTION_FLIP)
                } else {
                    sendGrade(AnkiContract.EASE_GOOD)
                }
                return true
            }
            KeyEvent.KEYCODE_1 -> {
                if (state.side == CardSide.ANSWER) sendGrade(AnkiContract.EASE_AGAIN)
                return true
            }
            KeyEvent.KEYCODE_2 -> {
                if (state.side == CardSide.ANSWER) sendGrade(AnkiContract.EASE_HARD)
                return true
            }
            KeyEvent.KEYCODE_3 -> {
                if (state.side == CardSide.ANSWER) sendGrade(AnkiContract.EASE_GOOD)
                return true
            }
            KeyEvent.KEYCODE_4 -> {
                if (state.side == CardSide.ANSWER) sendGrade(AnkiContract.EASE_EASY)
                return true
            }
            KeyEvent.KEYCODE_R -> {
                sendCustomAction(AnkiDriveService.ACTION_REPLAY)
                return true
            }
            KeyEvent.KEYCODE_S -> {
                sendCustomAction(AnkiDriveService.ACTION_SKIP)
                return true
            }
            KeyEvent.KEYCODE_B -> {
                sendCustomAction(AnkiDriveService.ACTION_BURY)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
