package com.ankidrive.app.session

import com.ankidrive.app.anki.ReviewCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class CardSide {
    QUESTION,
    ANSWER
}

data class DriveSessionState(
    val isActive: Boolean = false,
    val isPaused: Boolean = false,
    val deckId: Long = -1L,
    val deckName: String = "",
    val currentCard: ReviewCard? = null,
    val side: CardSide = CardSide.QUESTION,
    val reviewedCount: Int = 0,
    val skippedCount: Int = 0,
    val dueEstimate: Int = 0,
    val statusMessage: String = "Select a deck and tap Start (or pick a deck in Android Auto).",
    val ttsSpeed: Float = 1.1f,
    val skipImagesMathJax: Boolean = true,
    val keepScreenOn: Boolean = false,
    val lastError: String? = null
)

object SessionStateStore {
    private val _state = MutableStateFlow(DriveSessionState())
    val state: StateFlow<DriveSessionState> = _state.asStateFlow()

    fun update(transform: (DriveSessionState) -> DriveSessionState) {
        _state.update(transform)
    }
}
