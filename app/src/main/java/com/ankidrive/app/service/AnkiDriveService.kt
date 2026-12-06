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
import android.os.SystemClock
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

    override fun onCreate() {
        super.onCreate()
        repository = AnkiRepository(this)
        prefs = AppPrefs(this)
        tts = TtsSpeaker(this)
        keepAlive = SilentKeepAlive()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        createNotificationChannel()
        initPrefsIntoStore()

        mediaSession = MediaSessionCompat(this, "AnkiDriveService").apply {
            setCallback(sessionCallback)
            isActive = true
        }
        sessionToken = mediaSession.sessionToken
        publishPlaybackState(isPlaying = false)
        publishIdleMetadata()
    }

    override fun onDestroy() {
        keepAlive.stop()
        tts.shutdown()
        abandonAudioFocus()
        mediaSession.isActive = false
        mediaSession.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            try {
                MediaButtonReceiver.handleIntent(mediaSession, intent)
            } catch (t: Throwable) {
                AnkiDriveApp.saveError(this, "MediaButtonIntent", t)
            }
            when (intent.action) {
                CMD_START_DECK -> {
                    val deckId = intent.getLongExtra(EXTRA_DECK_ID, -1L)
                    val deckName = intent.getStringExtra(EXTRA_DECK_NAME) ?: "Deck"
                    val due = intent.getIntExtra(EXTRA_DUE_COUNT, 0)
                    // Satisfy startForegroundService() contract immediately before any async work
                    promoteForeground("Anki Drive", "Loading $deckName...")
                    if (deckId != -1L) {
                        startDeckSession(deckId, deckName, due)
                    }
                }
                CMD_FLIP -> handleFlipToAnswer()
                CMD_GRADE -> {
                    val ease = intent.getIntExtra(EXTRA_EASE, AnkiContract.EASE_GOOD)
                    handleGrade(ease)
                }
                CMD_REPLAY -> handleReplay()
                CMD_SKIP -> handleSkipSession()
                CMD_BURY -> handleBury()
                CMD_PAUSE_STOP -> pauseSession()
                CMD_REFRESH_SETTINGS -> initPrefsIntoStore()
            }
        }
        return START_STICKY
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

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        return BrowserRoot(ROOT_ID, null)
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
                val decksResult = withContext(Dispatchers.IO) { repository.getDecks() }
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

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            if (mediaId == null) return
            if (mediaId.startsWith(DECK_PREFIX)) {
                val deckId = mediaId.removePrefix(DECK_PREFIX).toLongOrNull() ?: return
                serviceScope.launch {
                    val deck = withContext(Dispatchers.IO) {
                        repository.getDecks().getOrNull()?.firstOrNull { it.id == deckId }
                    }
                    startDeckSession(
                        deckId = deckId,
                        deckName = deck?.name ?: "Deck $deckId",
                        dueEstimate = deck?.totalDue ?: 0
                    )
                }
            }
        }

        override fun onPlay() {
            handlePlayOrPauseToggle()
        }

        override fun onPause() {
            handlePlayOrPauseToggle()
        }

        override fun onSkipToNext() {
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
            when (action) {
                ACTION_REPLAY -> handleReplay()
                ACTION_SKIP -> handleSkipSession()
                ACTION_BURY -> handleBury()
                ACTION_STOP_SESSION -> pauseSession()
            }
        }
    }

    private fun handlePlayOrPauseToggle() {
        val st = SessionStateStore.state.value
        if (!st.isActive || st.currentCard == null) {
            val lastId = prefs.lastDeckId
            if (lastId != -1L) {
                startDeckSession(lastId, prefs.lastDeckName.ifBlank { "Anki Deck" }, st.dueEstimate)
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

    private fun startDeckSession(deckId: Long, deckName: String, dueEstimate: Int) {
        if (!requestAudioFocus()) {
            SessionStateStore.update { it.copy(lastError = "Could not gain audio focus.") }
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
                statusMessage = "Loading next card..."
            )
        }

        keepAlive.start()
        promoteForeground("Starting $deckName...", "Loading card")
        loadNextCard(deckId)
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
        if (!requestAudioFocus()) return

        SessionStateStore.update {
            it.copy(
                isPaused = false,
                statusMessage = "Resumed ${st.deckName}"
            )
        }
        keepAlive.start()
        publishStateAndNotify()
        val spoken = if (st.side == CardSide.QUESTION) card.questionSpeech else card.answerSpeech
        tts.speak(spoken, prefs.ttsSpeed)
    }

    private fun pauseSession() {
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
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleFlipToAnswer() {
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        if (st.isPaused) {
            resumeSession()
            return
        }
        if (st.side == CardSide.ANSWER) {
            tts.speak(card.answerSpeech, prefs.ttsSpeed)
            return
        }

        SessionStateStore.update {
            it.copy(
                side = CardSide.ANSWER,
                statusMessage = "Answer — Next: Good | Prev: Again | Play: Replay"
            )
        }
        publishStateAndNotify()
        tts.speak(card.answerSpeech, prefs.ttsSpeed)
    }

    private fun handleReplay() {
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        if (st.isPaused) {
            resumeSession()
            return
        }
        val spoken = if (st.side == CardSide.QUESTION) card.questionSpeech else card.answerSpeech
        tts.speak(spoken, prefs.ttsSpeed)
    }

    private fun handleGrade(ease: Int) {
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        if (st.isPaused) return

        val elapsed = (SystemClock.elapsedRealtime() - cardShownAtMs).coerceIn(1000L, 60_000L)
        tts.stop()

        serviceScope.launch {
            val ok = withContext(Dispatchers.IO) {
                repository.answerCard(card.noteId, card.cardOrd, ease, elapsed)
            }
            if (!ok) {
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
            loadNextCard(card.deckId)
        }
    }

    private fun handleSkipSession() {
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        tts.stop()

        skippedKeys.add(card.noteId to card.cardOrd)
        SessionStateStore.update {
            it.copy(
                skippedCount = skippedKeys.size,
                statusMessage = "Skipped for this session (still due in Anki)."
            )
        }
        loadNextCard(card.deckId)
    }

    private fun handleBury() {
        val st = SessionStateStore.state.value
        val card = st.currentCard ?: return
        tts.stop()

        serviceScope.launch {
            val ok = withContext(Dispatchers.IO) {
                repository.buryCard(card.noteId, card.cardOrd)
            }
            if (!ok) {
                SessionStateStore.update { it.copy(lastError = "Failed to bury card in AnkiDroid.") }
                return@launch
            }
            SessionStateStore.update {
                it.copy(
                    dueEstimate = (it.dueEstimate - 1).coerceAtLeast(0),
                    statusMessage = "Card buried until tomorrow."
                )
            }
            loadNextCard(card.deckId)
        }
    }

    private fun loadNextCard(deckId: Long) {
        val skipMedia = prefs.skipImagesMathJax
        serviceScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    repository.fetchNextCard(deckId, skippedKeys, skipMedia)
                }
                when (res) {
                    is FetchResult.Card -> {
                        val card = res.card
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
                        tts.speak(card.questionSpeech, prefs.ttsSpeed)
                    }

                    is FetchResult.DeckComplete -> {
                        keepAlive.stop()
                        abandonAudioFocus()
                        val skippedTotal = skippedKeys.size
                        val msg = if (skippedTotal > 0) {
                            "Session complete! $skippedTotal image or MathJax cards skipped for later on phone or PC."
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
                        try {
                            ServiceCompat.stopForeground(this@AnkiDriveService, ServiceCompat.STOP_FOREGROUND_DETACH)
                        } catch (_: Throwable) {
                        }
                    }

                    is FetchResult.Error -> {
                        keepAlive.stop()
                        SessionStateStore.update {
                            it.copy(
                                isPaused = true,
                                lastError = res.message,
                                statusMessage = res.message
                            )
                        }
                        publishPlaybackState(isPlaying = false)
                        updateMetadataFromState()
                        tts.speak(res.message, prefs.ttsSpeed)
                    }
                }
            } catch (t: Throwable) {
                AnkiDriveApp.saveError(this@AnkiDriveService, "LoadNextCard", t)
                keepAlive.stop()
                val msg = "Crash prevented while loading card: ${t.javaClass.simpleName}: ${t.message}"
                SessionStateStore.update {
                    it.copy(
                        isPaused = true,
                        lastError = msg,
                        statusMessage = msg
                    )
                }
            }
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
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val replayPi = serviceActionPendingIntent(1, CMD_REPLAY)
        val midPi = if (st.side == CardSide.QUESTION) {
            serviceActionPendingIntent(2, CMD_FLIP)
        } else {
            serviceActionPendingIntent(3, CMD_GRADE, AnkiContract.EASE_AGAIN)
        }
        val rightPi = if (st.side == CardSide.QUESTION) {
            serviceActionPendingIntent(4, CMD_PAUSE_STOP)
        } else {
            serviceActionPendingIntent(5, CMD_GRADE, AnkiContract.EASE_GOOD)
        }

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

    private fun serviceActionPendingIntent(requestCode: Int, action: String, ease: Int = -1): PendingIntent {
        val intent = Intent(this, AnkiDriveService::class.java).apply {
            this.action = action
            if (ease != -1) putExtra(EXTRA_EASE, ease)
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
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
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Google Maps turn prompt or short interruption: silence current speech, keep session alive
                tts.stop()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                pauseSession()
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        return try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()

            audioFocusRequest = req
            audioManager.requestAudioFocus(req) != AudioManager.AUDIOFOCUS_REQUEST_FAILED
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(this, "RequestAudioFocus", t)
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
    }

    companion object {
        const val ROOT_ID = "root"
        const val DECK_PREFIX = "deck:"
        const val CHANNEL_ID = "anki_drive_audio"
        const val NOTIF_ID = 4201

        const val ACTION_REPLAY = "com.ankidrive.app.ACTION_REPLAY"
        const val ACTION_SKIP = "com.ankidrive.app.ACTION_SKIP"
        const val ACTION_BURY = "com.ankidrive.app.ACTION_BURY"
        const val ACTION_STOP_SESSION = "com.ankidrive.app.ACTION_STOP_SESSION"

        const val CMD_START_DECK = "com.ankidrive.app.CMD_START_DECK"
        const val CMD_FLIP = "com.ankidrive.app.CMD_FLIP"
        const val CMD_GRADE = "com.ankidrive.app.CMD_GRADE"
        const val CMD_REPLAY = "com.ankidrive.app.CMD_REPLAY"
        const val CMD_SKIP = "com.ankidrive.app.CMD_SKIP"
        const val CMD_BURY = "com.ankidrive.app.CMD_BURY"
        const val CMD_PAUSE_STOP = "com.ankidrive.app.CMD_PAUSE_STOP"
        const val CMD_REFRESH_SETTINGS = "com.ankidrive.app.CMD_REFRESH_SETTINGS"

        const val EXTRA_DECK_ID = "extra_deck_id"
        const val EXTRA_DECK_NAME = "extra_deck_name"
        const val EXTRA_DUE_COUNT = "extra_due_count"
        const val EXTRA_EASE = "extra_ease"
    }
}
