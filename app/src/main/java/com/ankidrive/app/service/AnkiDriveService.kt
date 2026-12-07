package com.ankidrive.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import com.ankidrive.app.AnkiDriveApp
import com.ankidrive.app.R
import com.ankidrive.app.anki.AnkiContract
import com.ankidrive.app.anki.AnkiRepository
import com.ankidrive.app.anki.FetchResult
import com.ankidrive.app.session.AppPrefs
import com.ankidrive.app.session.CardSide
import com.ankidrive.app.session.SessionStateStore
import com.ankidrive.app.ui.MainActivity
import kotlinx.coroutines.CoroutineExceptionHandler
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

class AnkiDriveService : MediaBrowserServiceCompat() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AnkiDriveApp.saveError(this, "ServiceCoroutine", throwable)
        SessionStateStore.update {
            it.copy(
                isPaused = true,
                lastError = "${throwable.javaClass.simpleName}: ${throwable.message}"
            )
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)

    /** Detached scope for blocking AnkiDroid calls; see [ankiCall]. */
    private val ankiIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private lateinit var repository: AnkiRepository
    private lateinit var prefs: AppPrefs
    private lateinit var tts: TtsSpeaker
    private lateinit var keepAlive: SilentKeepAlive
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private val skippedKeys: MutableSet<Pair<Long, Int>> =
        Collections.synchronizedSet(mutableSetOf())
    private var cardShownAtMs: Long = 0L

    /** Grade / skip / bury / load in progress. While active, card inputs are ignored so a
     *  double-press can't grade the same card twice or race two loads against each other. */
    private var cardOpJob: Job? = null

    /** Timestamp of the last accepted transport control, for debouncing duplicate head-unit events. */
    private var lastTransportAtMs: Long = 0L

    /** Whether we currently hold audio focus (false while a nav prompt / call has it). */
    private var hasAudioFocus = false

    /** Speech was cut off (or deferred) by a focus loss; replay the current side when focus returns. */
    private var replayOnFocusGain = false

    /** True once the service has been started (not merely bound by Android Auto). */
    private var isStartedService = false

    /** A deck start is being looked up; keep the foreground notification meanwhile. */
    private var pendingDeckStart = false

    override fun onCreate() {
        super.onCreate()
        repository = AnkiRepository(this)
        prefs = AppPrefs(this)
        tts = TtsSpeaker(this)
        applyVoicePrefs()
        keepAlive = SilentKeepAlive()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        createNotificationChannel()
        initPrefsIntoStore()

        // SessionStateStore outlives the service (it's a process singleton). If the service was
        // destroyed mid-session and recreated, we hold no audio focus and no keep-alive, so the
        // session must come back paused rather than pretending to still be playing.
        SessionStateStore.update {
            if (it.isActive && !it.isPaused) {
                it.copy(isPaused = true, statusMessage = "Paused — tap Play or Next to resume.")
            } else it
        }

        mediaSession = MediaSessionCompat(this, "AnkiDriveService").apply {
            setCallback(sessionCallback)
            setSessionActivity(openAppPendingIntent())
            isActive = true
        }
        sessionToken = mediaSession.sessionToken
        publishPlaybackState(isPlaying = false)
        updateMetadataFromState()
    }

    override fun onDestroy() {
        Log.w(LOG_TAG, "onDestroy (session active=${SessionStateStore.state.value.isActive})")
        serviceScope.cancel()
        ankiIoScope.cancel()
        keepAlive.stop()
        tts.shutdown()
        abandonAudioFocus()
        try {
            mediaSession.isActive = false
            mediaSession.release()
        } catch (_: Throwable) {
        }
        SessionStateStore.update {
            if (it.isActive) it.copy(isPaused = true, statusMessage = "Paused — tap Play or Next to resume.") else it
        }
        super.onDestroy()
    }

    /**
     * The service must be exported (Android Auto, System UI and Bluetooth need to reach it), so
     * this entry point is reachable by every app on the device. It therefore accepts NO private
     * commands: only standard media-button intents (the same thing any app can already do by
     * dispatching a media key) and our own self-start from [ensureStarted]. The app's UI and
     * notification drive the session through the MediaSession instead.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isStartedService = true
        if (intent == null) return START_STICKY

        when (intent.action) {
            Intent.ACTION_MEDIA_BUTTON -> {
                // MediaButtonReceiver uses startForegroundService(), so startForeground() must be
                // called promptly or the app is killed with ForegroundServiceDidNotStartInTimeException,
                // even if the button turns out to do nothing (e.g. no deck has ever been chosen).
                promoteForeground("Anki Drive", SessionStateStore.state.value.statusMessage)
                try {
                    MediaButtonReceiver.handleIntent(mediaSession, intent)
                } catch (t: Throwable) {
                    AnkiDriveApp.saveError(this, "MediaButtonIntent", t)
                }
                settleForegroundAfterStart()
            }

            null -> {
                // Our own ensureStarted() (also uses startForegroundService()).
                promoteForeground("Anki Drive", SessionStateStore.state.value.statusMessage)
                settleForegroundAfterStart()
            }

            else -> {
                // Unknown action from another app: ignore. If it was sent with
                // startForegroundService() we still have to satisfy that contract.
                promoteForeground("Anki Drive", SessionStateStore.state.value.statusMessage)
                settleForegroundAfterStart()
            }
        }
        return START_STICKY
    }

    /** After a forced startForeground(), drop back out of the foreground if nothing is playing. */
    private fun settleForegroundAfterStart() {
        val st = SessionStateStore.state.value
        when {
            st.isActive && !st.isPaused -> Unit
            st.isActive || pendingDeckStart -> {
                if (!pendingDeckStart) stopForegroundSafely(remove = false)
            }
            else -> stopForegroundSafely(remove = true)
        }
    }

    /**
     * Only known media surfaces may browse decks or obtain a controller through the browser.
     * The framework verifies that [clientPackageName] really belongs to [clientUid], so these
     * names cannot be spoofed by another app.
     */
    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot? {
        if (!isAllowedBrowserClient(clientPackageName, clientUid)) {
            Log.w(LOG_TAG, "Refused media browser connection from $clientPackageName (uid $clientUid)")
            return null
        }
        return BrowserRoot(ROOT_ID, null)
    }

    private fun initPrefsIntoStore() {
        SessionStateStore.update {
            it.copy(
                ttsSpeed = prefs.ttsSpeed,
                skipImagesMathJax = prefs.skipImagesMathJax,
                keepScreenOn = prefs.keepScreenOn
            )
        }
    }

    private fun isAllowedBrowserClient(packageName: String, uid: Int): Boolean {
        if (uid == Process.myUid()) return true
        if (uid == Process.SYSTEM_UID) return true
        return packageName in ALLOWED_BROWSER_PACKAGES
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        if (parentId != ROOT_ID) {
            result.sendResult(mutableListOf())
            return
        }

        result.detach()
        serviceScope.launch {
            val items = mutableListOf<MediaBrowserCompat.MediaItem>()
            try {
                val decksResult = ankiCall("getDecks(browse)") { repository.getDecks() }
                    ?: kotlin.Result.failure(IllegalStateException("AnkiDroid is not responding. Open AnkiDroid on your phone, then try again."))
                decksResult.onSuccess { decks ->
                    if (decks.isEmpty()) {
                        items.add(
                            buildStatusItem(
                                id = "status:empty",
                                title = "No AnkiDroid decks found",
                                subtitle = "Open AnkiDroid and check your collection."
                            )
                        )
                    } else {
                        for (deck in decks) {
                            val desc = MediaDescriptionCompat.Builder()
                                .setMediaId("$DECK_PREFIX${deck.id}")
                                .setTitle(deck.name)
                                .setSubtitle(deck.subtitleLabel())
                                .build()
                            items.add(
                                MediaBrowserCompat.MediaItem(
                                    desc,
                                    MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                                )
                            )
                        }
                    }
                }.onFailure { err ->
                    items.add(
                        buildStatusItem(
                            id = "status:error",
                            title = "Enable AnkiDroid Permission",
                            subtitle = err.message ?: "Open Anki Drive on phone to grant API permission."
                        )
                    )
                }
            } catch (t: Throwable) {
                AnkiDriveApp.saveError(this@AnkiDriveService, "OnLoadChildren", t)
                items.add(
                    buildStatusItem(
                        id = "status:error",
                        title = "Error loading decks",
                        subtitle = "${t.javaClass.simpleName}: ${t.message}"
                    )
                )
            }

            result.sendResult(items)
        }
    }

    private fun buildStatusItem(id: String, title: String, subtitle: String): MediaBrowserCompat.MediaItem {
        val desc = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .build()
        return MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
    }

    /**
     * Head units and Bluetooth stacks sometimes deliver one physical press twice (e.g. both a
     * media key event and a transport control). Without this, one press of Next on the question
     * would flip to the answer AND immediately grade it Good.
     */
    private fun acceptTransport(what: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        val st = SessionStateStore.state.value
        if (now - lastTransportAtMs < TRANSPORT_DEBOUNCE_MS) {
            trace("input '$what' DROPPED (debounce)")
            return false
        }
        lastTransportAtMs = now
        trace(
            "input '$what' side=${st.side} active=${st.isActive} paused=${st.isPaused} " +
                "card=${st.currentCard != null} busy=${isCardOpInFlight()} focus=$hasAudioFocus"
        )
        return true
    }

    private fun isCardOpInFlight(): Boolean = cardOpJob?.isActive == true

    private fun trace(msg: String) {
        Log.i(LOG_TAG, msg)
    }

    /**
     * Runs a blocking AnkiDroid ContentProvider call off the main thread with a hard timeout.
     *
     * A provider call can block indefinitely if AnkiDroid is frozen/killed by the OEM battery
     * manager or stuck on its own database lock. withContext(IO) can't be abandoned (it waits for
     * the blocking call), which would leave cardOpJob active forever and silently swallow every
     * later button press. Running it in a separate scope lets us give up and recover; the stray
     * call finishes (or not) in the background. Returns null on timeout.
     */
    private suspend fun <T : Any> ankiCall(name: String, block: () -> T): T? {
        val start = SystemClock.elapsedRealtime()
        val deferred = ankiIoScope.async { block() }
        val result = withTimeoutOrNull(ANKI_CALL_TIMEOUT_MS) { deferred.await() }
        val took = SystemClock.elapsedRealtime() - start
        if (result == null) {
            Log.w(LOG_TAG, "$name TIMED OUT after ${took}ms")
            AnkiDriveApp.saveError(
                this, "AnkiDroidTimeout",
                IllegalStateException("$name did not return within ${ANKI_CALL_TIMEOUT_MS}ms")
            )
        } else if (took > SLOW_CALL_LOG_MS) {
            Log.w(LOG_TAG, "$name slow: ${took}ms")
        } else {
            trace("$name ok in ${took}ms")
        }
        return result
    }

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            if (mediaId == null) return
            if (mediaId.startsWith(DECK_PREFIX)) {
                val deckId = mediaId.removePrefix(DECK_PREFIX).toLongOrNull() ?: return
                if (!acceptTransport("playFromMediaId $mediaId")) return
                // Promote immediately (while the user's tap still grants a foreground
                // exemption) rather than after the deck lookup completes.
                pendingDeckStart = true
                ensureStarted()
                promoteForeground("Anki Drive", "Loading deck...")
                serviceScope.launch {
                    try {
                        // Look the deck up rather than trusting a caller-supplied name/count.
                        val decks = ankiCall("getDecks(start)") { repository.getDecks() }
                        if (decks == null) {
                            tts.speak("AnkiDroid is not responding. Open AnkiDroid on your phone, then try again.", prefs.ttsSpeed)
                            return@launch
                        }
                        val deck = decks.getOrNull()?.firstOrNull { it.id == deckId }
                        if (deck == null) {
                            tts.speak("That deck could not be found in AnkiDroid.", prefs.ttsSpeed)
                            SessionStateStore.update { it.copy(lastError = "Deck $deckId not found in AnkiDroid.") }
                            return@launch
                        }
                        startDeckSession(deck.id, deck.name, deck.totalDue)
                    } finally {
                        pendingDeckStart = false
                        settleForegroundAfterStart()
                    }
                }
            }
        }

        override fun onPlay() {
            if (!acceptTransport("play")) return
            handlePlayOrPauseToggle()
        }

        override fun onPause() {
            if (!acceptTransport("pause")) return
            handlePlayOrPauseToggle()
        }

        override fun onSkipToNext() {
            if (!acceptTransport("next")) return
            val st = SessionStateStore.state.value
            if (!st.isActive || st.currentCard == null) return
            if (st.isPaused) {
                resumeSession()
                return
            }
            if (st.side == CardSide.QUESTION) {
                handleFlipToAnswer()
            } else {
                handleGrade(AnkiContract.EASE_GOOD)
            }
        }

        override fun onSkipToPrevious() {
            if (!acceptTransport("previous")) return
            val st = SessionStateStore.state.value
            if (!st.isActive || st.currentCard == null) return
            if (st.isPaused) {
                resumeSession()
                return
            }
            if (st.side == CardSide.QUESTION) {
                handleReplay()
            } else {
                handleGrade(AnkiContract.EASE_AGAIN)
            }
        }

        override fun onStop() {
            pauseSession()
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            if (!acceptTransport("custom $action")) return
            when (action) {
                ACTION_REPLAY -> handleReplay()
                ACTION_SKIP -> handleSkipSession()
                ACTION_BURY -> handleBury()
                ACTION_STOP_SESSION -> pauseSession()
                // Used by the phone UI (only reachable by allowlisted MediaBrowser clients).
                ACTION_FLIP -> handleFlipToAnswer()
                ACTION_GRADE -> handleGrade(extras?.getInt(EXTRA_EASE, -1) ?: -1)
                ACTION_PREVIEW_VOICES -> previewVoices()
            }
        }
    }

    private fun handlePlayOrPauseToggle() {
        if (isCardOpInFlight()) return
        val st = SessionStateStore.state.value
        if (!st.isActive || st.currentCard == null) {
            val lastId = if (st.deckId != -1L) st.deckId else prefs.lastDeckId
            if (lastId != -1L) {
                val name = st.deckName.ifBlank { prefs.lastDeckName.ifBlank { "Anki Deck" } }
                startDeckSession(lastId, name, st.dueEstimate)
            } else {
                tts.speak("Pick a deck in Android Auto or on your phone to start.", prefs.ttsSpeed)
            }
            return
        }

        if (st.isPaused) {
            resumeSession()
            return
        }

        if (st.side == CardSide.QUESTION) {
            handleFlipToAnswer()
        } else {
            handleReplay()
        }
    }

    /**
     * Makes this a *started* service. When Android Auto only binds to the MediaBrowserService,
     * the service is destroyed as soon as AA unbinds (screen change, disconnect), killing the
     * session mid-drive. Starting it keeps it alive until we explicitly stop.
     */
    private fun ensureStarted() {
        if (isStartedService) return
        try {
            ContextCompat.startForegroundService(this, Intent(this, AnkiDriveService::class.java))
            isStartedService = true
        } catch (t: Throwable) {
            // Background-start restrictions: still try startForeground() below.
            AnkiDriveApp.saveError(this, "EnsureStarted", t)
        }
    }

    private fun startDeckSession(deckId: Long, deckName: String, dueEstimate: Int) {
        if (!requestAudioFocus()) {
            SessionStateStore.update { it.copy(lastError = "Could not gain audio focus (is a call in progress?).") }
            tts.speak("Could not start. Another app is using audio.", prefs.ttsSpeed)
            return
        }

        if (SessionStateStore.state.value.deckId != deckId) {
            skippedKeys.clear()
        }
        prefs.lastDeckId = deckId
        prefs.lastDeckName = deckName

        SessionStateStore.update {
            it.copy(
                isActive = true,
                isPaused = false,
                deckId = deckId,
                deckName = deckName,
                dueEstimate = dueEstimate,
                reviewedCount = if (it.deckId == deckId) it.reviewedCount else 0,
                skippedCount = skippedKeys.size,
                lastError = null,
                currentCard = null,
                side = CardSide.QUESTION,
                statusMessage = "Loading next card..."
            )
        }

        ensureStarted()
        keepAlive.start()
        promoteForeground("Starting $deckName...", "Loading card")
        cardOpJob?.cancel()
        cardOpJob = serviceScope.launch { loadNextCardInternal(deckId) }
    }

    private fun resumeSession() {
        val st = SessionStateStore.state.value
        val card = st.currentCard
        if (card == null) {
            if (st.deckId != -1L) {
                startDeckSession(st.deckId, st.deckName, st.dueEstimate)
            }
            return
        }
        if (!requestAudioFocus()) {
            tts.speak("Could not resume. Another app is using audio.", prefs.ttsSpeed)
            return
        }

        SessionStateStore.update {
            it.copy(
                isPaused = false,
                lastError = null,
                statusMessage = "Resumed ${st.deckName}"
            )
        }
        ensureStarted()
        keepAlive.start()
        publishStateAndNotify()
        val spoken = if (st.side == CardSide.QUESTION) card.questionSpeech else card.answerSpeech
        speakCard(spoken)
    }

    private fun pauseSession() {
        trace("pauseSession")
        tts.stop()
        keepAlive.stop()
        abandonAudioFocus()

        SessionStateStore.update {
            if (!it.isActive) it
            else it.copy(
                isPaused = true,
                statusMessage = "Paused — tap Play or Next to resume."
            )
        }

        publishPlaybackState(isPlaying = false)
        updateMetadataFromState()
        val st = SessionStateStore.state.value
        if (st.isActive) {
            promoteForeground("Paused: ${st.deckName}", "Tap Play to resume")
            stopForegroundSafely(remove = false)
        }
        refreshBrowseTree()
    }

    private fun handleFlipToAnswer() {
        if (isCardOpInFlight()) return
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        if (st.isPaused) {
            resumeSession()
            return
        }
        if (st.side == CardSide.ANSWER) {
            speakCard(card.answerSpeech)
            return
        }

        SessionStateStore.update {
            it.copy(
                side = CardSide.ANSWER,
                statusMessage = "Answer — Next: Good | Prev: Again | Play: Replay"
            )
        }
        publishStateAndNotify()
        speakCard(card.answerSpeech)
    }

    private fun handleReplay() {
        if (isCardOpInFlight()) return
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        if (st.isPaused) {
            resumeSession()
            return
        }
        val spoken = if (st.side == CardSide.QUESTION) card.questionSpeech else card.answerSpeech
        speakCard(spoken)
    }

    private fun handleGrade(ease: Int) {
        if (isCardOpInFlight()) return
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        if (st.isPaused) return
        // Never grade a card whose answer hasn't been revealed (e.g. a stale notification button).
        if (st.side != CardSide.ANSWER) return
        if (ease !in AnkiContract.EASE_AGAIN..card.buttonCount.coerceIn(2, 4)) return
        val safeEase = ease

        val elapsed = (SystemClock.elapsedRealtime() - cardShownAtMs).coerceIn(1000L, 60_000L)
        tts.stop()

        cardOpJob = serviceScope.launch {
            trace("grade ease=$safeEase note=${card.noteId} ord=${card.cardOrd}")
            val result = ankiCall("answerCard") {
                repository.answerCardIfTop(card.deckId, card.noteId, card.cardOrd, safeEase, elapsed)
            }
            if (result == null) {
                failToPaused("AnkiDroid stopped responding while saving the grade. Tap Play to continue.")
                return@launch
            }
            trace("answer result=$result")
            if (result == AnkiRepository.AnswerResult.NOT_AT_TOP) {
                // Another card (typically a learning card whose timer ran out) is now first in
                // AnkiDroid's queue, so this grade can't be saved. Show that card; this one will
                // come back later in the session.
                tts.speak("Another card is due first.", prefs.ttsSpeed)
                loadNextCardInternal(card.deckId)
                return@launch
            }
            if (result != AnkiRepository.AnswerResult.SAVED) {
                SessionStateStore.update {
                    it.copy(lastError = "Failed to save grade to AnkiDroid.")
                }
                tts.speak("Could not save grade to AnkiDroid.", prefs.ttsSpeed)
                return@launch
            }

            SessionStateStore.update {
                it.copy(
                    reviewedCount = it.reviewedCount + 1,
                    dueEstimate = (it.dueEstimate - 1).coerceAtLeast(0),
                    lastError = null
                )
            }
            loadNextCardInternal(card.deckId)
        }
    }

    private fun handleSkipSession() {
        if (isCardOpInFlight()) return
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        tts.stop()

        // AnkiDroid only accepts answers for the top card, so a skipped card can't simply stay in
        // the queue ahead of the others: fetchNextCard buries it (back tomorrow, or via Unbury).
        skippedKeys.add(card.noteId to card.cardOrd)
        trace("skip note=${card.noteId} ord=${card.cardOrd}")
        SessionStateStore.update {
            it.copy(
                skippedCount = skippedKeys.size,
                statusMessage = "Skipped — set aside until tomorrow (Unbury in AnkiDroid to see it today)."
            )
        }
        cardOpJob = serviceScope.launch { loadNextCardInternal(card.deckId) }
    }

    private fun handleBury() {
        if (isCardOpInFlight()) return
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        tts.stop()

        cardOpJob = serviceScope.launch {
            trace("bury note=${card.noteId} ord=${card.cardOrd}")
            val ok = ankiCall("buryCard") {
                repository.buryCard(card.noteId, card.cardOrd)
            }
            if (ok == null) {
                failToPaused("AnkiDroid stopped responding while burying the card. Tap Play to continue.")
                return@launch
            }
            if (!ok) {
                SessionStateStore.update { it.copy(lastError = "Failed to bury card in AnkiDroid.") }
                tts.speak("Could not bury card.", prefs.ttsSpeed)
                return@launch
            }
            SessionStateStore.update {
                it.copy(
                    dueEstimate = (it.dueEstimate - 1).coerceAtLeast(0),
                    statusMessage = "Card buried until tomorrow."
                )
            }
            loadNextCardInternal(card.deckId)
        }
    }

    /** Speaks card content, deferring it if another app (e.g. Maps) currently holds audio focus. */
    private fun speakCard(text: String) {
        if (!hasAudioFocus) {
            replayOnFocusGain = true
            return
        }
        replayOnFocusGain = false
        applyVoicePrefs()
        tts.speak(text, prefs.ttsSpeed)
    }

    /** Copies the voice settings (changed on the phone screen) into the speaker. */
    private fun applyVoicePrefs() {
        tts.distinctBracketVoice = prefs.bracketVoice
        tts.normalVoiceName = prefs.normalVoiceName
        tts.bracketVoiceName = prefs.bracketVoiceName
        tts.bracketPitch = prefs.bracketPitch
    }

    /** Lets the settings screen audition the chosen voices through the real speech path. */
    private fun previewVoices() {
        applyVoicePrefs()
        tts.speak(VOICE_PREVIEW_TEXT, prefs.ttsSpeed)
    }

    private suspend fun loadNextCardInternal(deckId: Long) {
        val skipMedia = prefs.skipImagesMathJax
        try {
            val res = ankiCall("fetchNextCard") {
                repository.fetchNextCard(deckId, skippedKeys, skipMedia)
            } ?: FetchResult.Error("AnkiDroid stopped responding while loading the next card. Tap Play to retry.")
            trace(
                "fetchNextCard -> " + when (res) {
                    is FetchResult.Card -> "Card note=${res.card.noteId} ord=${res.card.cardOrd} buried=${res.newlySkippedCount}"
                    is FetchResult.DeckComplete -> "DeckComplete buried=${res.newlySkippedCount}"
                    is FetchResult.Error -> "Error: ${res.message}"
                }
            )
            when (res) {
                is FetchResult.Card -> {
                    val card = res.card
                    // Skip/bury may have been pressed while paused, in which case focus and the
                    // keep-alive were released; re-acquire before we start talking.
                    requestAudioFocus()
                    keepAlive.start()
                    cardShownAtMs = SystemClock.elapsedRealtime()
                    SessionStateStore.update {
                        it.copy(
                            isActive = true,
                            isPaused = false,
                            currentCard = card,
                            side = CardSide.QUESTION,
                            skippedCount = skippedKeys.size,
                            lastError = null,
                            statusMessage = "Question — Next/Play: Show Answer | Prev: Replay"
                        )
                    }
                    publishStateAndNotify()
                    speakCard(card.questionSpeech)
                }

                is FetchResult.DeckComplete -> {
                    keepAlive.stop()
                    val skippedTotal = skippedKeys.size
                    val msg = if (skippedTotal > 0) {
                        "Session complete! $skippedTotal skipped or image cards were set aside until tomorrow. " +
                            "Use Unbury in AnkiDroid to review them today."
                    } else {
                        "Deck complete! No more due cards."
                    }
                    SessionStateStore.update {
                        it.copy(
                            isActive = false,
                            isPaused = false,
                            currentCard = null,
                            skippedCount = skippedTotal,
                            statusMessage = msg
                        )
                    }
                    publishPlaybackState(isPlaying = false)
                    updateMetadataFromState()
                    tts.speak(msg, prefs.ttsSpeed)
                    abandonAudioFocus()
                    stopForegroundSafely(remove = false)
                    refreshBrowseTree()
                }

                is FetchResult.Error -> {
                    failToPaused(res.message)
                }
            }
        } catch (ce: CancellationException) {
            // Superseded by a newer load (e.g. a different deck was started): not an error.
            throw ce
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this@AnkiDriveService, "LoadNextCard", t)
            failToPaused("Crash prevented while loading card: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Puts the session into a paused state after a load failure. The current card is cleared:
     * it has usually just been graded, so leaving it "current" would let the next press grade
     * it a second time. Resuming reloads from AnkiDroid instead.
     */
    private fun failToPaused(message: String) {
        Log.w(LOG_TAG, "failToPaused: $message")
        keepAlive.stop()
        SessionStateStore.update {
            it.copy(
                isPaused = true,
                currentCard = null,
                side = CardSide.QUESTION,
                lastError = message,
                statusMessage = message
            )
        }
        publishPlaybackState(isPlaying = false)
        updateMetadataFromState()
        tts.speak(message, prefs.ttsSpeed)
        abandonAudioFocus()
        stopForegroundSafely(remove = false)
    }

    private fun refreshBrowseTree() {
        try {
            notifyChildrenChanged(ROOT_ID)
        } catch (_: Throwable) {
        }
    }

    private fun stopForegroundSafely(remove: Boolean) {
        try {
            ServiceCompat.stopForeground(
                this,
                if (remove) ServiceCompat.STOP_FOREGROUND_REMOVE else ServiceCompat.STOP_FOREGROUND_DETACH
            )
        } catch (_: Throwable) {
        }
    }

    private fun publishStateAndNotify() {
        val st = SessionStateStore.state.value
        publishPlaybackState(isPlaying = st.isActive && !st.isPaused)
        updateMetadataFromState()
        val card = st.currentCard
        if (card != null) {
            val sideLabel = if (st.side == CardSide.QUESTION) "Question" else "Answer"
            val body = if (st.side == CardSide.QUESTION) card.questionDisplay else card.answerDisplay
            promoteForeground("${st.deckName} • $sideLabel", body.take(200))
        }
    }

    private fun publishPlaybackState(isPlaying: Boolean) {
        try {
            val stateCode = if (isPlaying) {
                PlaybackStateCompat.STATE_PLAYING
            } else {
                PlaybackStateCompat.STATE_PAUSED
            }
            val actions = PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID

            val playbackState = PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(stateCode, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_REPLAY,
                        "Replay",
                        R.drawable.ic_replay
                    ).build()
                )
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_SKIP,
                        "Skip",
                        R.drawable.ic_skip
                    ).build()
                )
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_BURY,
                        "Bury",
                        R.drawable.ic_bury
                    ).build()
                )
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_STOP_SESSION,
                        "Pause",
                        R.drawable.ic_stop
                    ).build()
                )
                .build()

            mediaSession.setPlaybackState(playbackState)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "PublishPlaybackState", t)
        }
    }

    private fun updateMetadataFromState() {
        try {
            val st = SessionStateStore.state.value
            val card = st.currentCard
            if (card == null) {
                publishIdleMetadata()
                return
            }

            val title = (if (st.side == CardSide.QUESTION) {
                card.questionDisplay
            } else {
                card.answerDisplay
            }).take(300)
            val artist = if (st.isPaused) {
                "PAUSED • Play/Next to resume"
            } else if (st.side == CardSide.QUESTION) {
                "QUESTION • Next/Play: Answer | Prev: Replay"
            } else {
                "ANSWER • Next: Good | Prev: Again | Play: Replay"
            }
            val album = "${st.deckName} • ${st.reviewedCount} done, ${st.skippedCount} skipped"

            val metadata = MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, -1L)
                .build()

            mediaSession.setMetadata(metadata)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "UpdateMetadata", t)
        }
    }

    private fun publishIdleMetadata() {
        try {
            val st = SessionStateStore.state.value
            val metadata = MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, st.statusMessage.take(300))
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Anki Drive")
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "Select a deck to begin")
                .build()
            mediaSession.setMetadata(metadata)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "PublishIdleMetadata", t)
        }
    }

    private fun promoteForeground(title: String, content: String) {
        try {
            val notification = buildNotification(title.take(120), content.take(200))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "PromoteForeground", t)
            SessionStateStore.update {
                it.copy(lastError = "Notification/foreground error (${t.javaClass.simpleName}): ${t.message}")
            }
        }
    }

    private fun buildNotification(title: String, content: String): Notification {
        val st = SessionStateStore.state.value
        val openAppIntent = openAppPendingIntent()

        // Buttons are standard media-key intents, mapped onto the same transport controls as the
        // steering wheel (see sessionCallback), so the notification needs no private commands:
        //   Question side: Replay = Previous, Answer = Next, Pause = Stop
        //   Answer side:   Replay = Play,     Again = Previous, Good = Next
        val onQuestion = st.side == CardSide.QUESTION
        val replayPi = mediaButtonIntent(
            if (onQuestion) PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS else PlaybackStateCompat.ACTION_PLAY
        )
        val midPi = mediaButtonIntent(
            if (onQuestion) PlaybackStateCompat.ACTION_SKIP_TO_NEXT else PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        )
        val rightPi = mediaButtonIntent(
            if (onQuestion) PlaybackStateCompat.ACTION_STOP else PlaybackStateCompat.ACTION_SKIP_TO_NEXT
        )

        val midLabel = if (st.side == CardSide.QUESTION) "Answer" else "Again"
        val rightLabel = if (st.side == CardSide.QUESTION) "Pause" else "Good"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_anki_drive)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(openAppIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .addAction(R.drawable.ic_replay, "Replay", replayPi)
            .addAction(R.drawable.ic_skip, midLabel, midPi)
            .addAction(R.drawable.ic_stop, rightLabel, rightPi)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun openAppPendingIntent(): PendingIntent {
        return PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun mediaButtonIntent(action: Long): PendingIntent? {
        return MediaButtonReceiver.buildMediaButtonPendingIntent(this, action)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        // Delivered on the main looper; post anyway so we never re-enter a handler mid-update.
        serviceScope.launch { onAudioFocusChanged(change) }
    }

    private fun onAudioFocusChanged(change: Int) {
        val st = SessionStateStore.state.value
        trace("audio focus change=$change replayPending=$replayOnFocusGain")
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (replayOnFocusGain && st.isActive && !st.isPaused && !isCardOpInFlight()) {
                    // A nav prompt / delayed focus interrupted the card: read the current side again.
                    st.currentCard?.let { card ->
                        val spoken = if (st.side == CardSide.QUESTION) card.questionSpeech else card.answerSpeech
                        speakCard(spoken)
                    }
                }
                replayOnFocusGain = false
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Google Maps turn prompt or short interruption: silence current speech, keep the
                // session alive, and replay the interrupted card side when focus comes back.
                hasAudioFocus = false
                if (st.isActive && !st.isPaused && st.currentCard != null) {
                    replayOnFocusGain = true
                }
                tts.stop()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                replayOnFocusGain = false
                pauseSession()
            }
        }
    }

    /**
     * Returns true if the session may proceed. A delayed grant also returns true: speech is then
     * deferred by [speakCard] until AUDIOFOCUS_GAIN arrives.
     */
    private fun requestAudioFocus(): Boolean {
        // A live request means we either hold focus or are temporarily ducked out / waiting for a
        // delayed grant; GAIN will arrive on its own. Re-requesting mid-interruption can fail and
        // would orphan the registration.
        if (audioFocusRequest != null) return true
        return try {
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()

            audioFocusRequest = req
            when (audioManager.requestAudioFocus(req)) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                    hasAudioFocus = true
                    true
                }
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                    hasAudioFocus = false
                    replayOnFocusGain = true
                    true
                }
                else -> {
                    hasAudioFocus = false
                    audioFocusRequest = null
                    false
                }
            }
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "RequestAudioFocus", t)
            // Fail open: better to talk over something than to be silently stuck.
            hasAudioFocus = true
            true
        }
    }

    private fun abandonAudioFocus() {
        try {
            audioFocusRequest?.let {
                audioManager.abandonAudioFocusRequest(it)
            }
        } catch (_: Throwable) {
        }
        audioFocusRequest = null
        hasAudioFocus = false
        replayOnFocusGain = false
    }

    companion object {
        const val ROOT_ID = "root"
        const val DECK_PREFIX = "deck:"
        const val CHANNEL_ID = "anki_drive_audio"
        const val NOTIF_ID = 4201
        private const val TRANSPORT_DEBOUNCE_MS = 400L
        private const val ANKI_CALL_TIMEOUT_MS = 20_000L
        private const val SLOW_CALL_LOG_MS = 2_000L

        const val ACTION_REPLAY = "com.ankidrive.app.ACTION_REPLAY"
        const val ACTION_SKIP = "com.ankidrive.app.ACTION_SKIP"
        const val ACTION_BURY = "com.ankidrive.app.ACTION_BURY"
        const val ACTION_STOP_SESSION = "com.ankidrive.app.ACTION_STOP_SESSION"

        /** Phone-UI-only custom actions (not advertised in the PlaybackState). */
        const val ACTION_FLIP = "com.ankidrive.app.ACTION_FLIP"
        const val ACTION_GRADE = "com.ankidrive.app.ACTION_GRADE"
        const val EXTRA_EASE = "extra_ease"
        const val ACTION_PREVIEW_VOICES = "com.ankidrive.app.ACTION_PREVIEW_VOICES"
        private const val VOICE_PREVIEW_TEXT =
            "This is the normal voice. (And this is the bracket voice.) Back to normal."

        private const val LOG_TAG = "AnkiDriveService"

        /**
         * Media surfaces allowed to browse decks and control the session via MediaBrowser
         * (in addition to this app and the system uid). Everything else is refused in onGetRoot.
         */
        private val ALLOWED_BROWSER_PACKAGES = setOf(
            "com.google.android.projection.gearhead",   // Android Auto
            "com.android.systemui",                     // Media controls / lock screen
            "com.android.bluetooth",                    // AVRCP browsing on Bluetooth head units
            "com.google.android.googlequicksearchbox",  // Google Assistant ("play Anki Drive")
            "com.google.android.carassistant"           // Assistant on Android Automotive
        )
    }
}
