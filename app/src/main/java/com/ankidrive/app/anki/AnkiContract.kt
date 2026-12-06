package com.ankidrive.app.anki

import android.net.Uri

object AnkiContract {
    const val ANKIDROID_PACKAGE = "com.ichi2.anki"
    const val AUTHORITY = "com.ichi2.anki.flashcards"
    const val PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"

    val DECK_ALL_URI: Uri = Uri.parse("content://$AUTHORITY/decks")
    val REVIEW_INFO_URI: Uri = Uri.parse("content://$AUTHORITY/schedule")
    val NOTES_URI: Uri = Uri.parse("content://$AUTHORITY/notes")

    object Deck {
        const val DECK_ID = "deck_id"
        const val DECK_NAME = "deck_name"
        const val DECK_COUNTS = "deck_counts"
    }

    object ReviewInfo {
        const val NOTE_ID = "note_id"
        const val CARD_ORD = "ord"
        const val BUTTON_COUNT = "button_count"
        const val NEXT_REVIEW_TIMES = "next_review_times"
        const val EASE = "answer_ease"
        const val TIME_TAKEN = "time_taken"
        const val BURY = "buried"
    }

    object Note {
        const val FLDS = "flds"
        const val MID = "mid"
    }

    object Card {
        const val QUESTION_SIMPLE = "question_simple"
        const val ANSWER_PURE = "answer_pure"
        const val ANSWER_SIMPLE = "answer_simple"
        const val QUESTION = "question"
        const val ANSWER = "answer"
    }

    const val EASE_AGAIN = 1
    const val EASE_HARD = 2
    const val EASE_GOOD = 3
    const val EASE_EASY = 4

    fun noteUri(noteId: Long): Uri = Uri.withAppendedPath(NOTES_URI, noteId.toString())

    fun cardUri(noteId: Long, cardOrd: Int): Uri =
        NOTES_URI.buildUpon()
            .appendPath(noteId.toString())
            .appendPath("cards")
            .appendPath(cardOrd.toString())
            .build()
}
