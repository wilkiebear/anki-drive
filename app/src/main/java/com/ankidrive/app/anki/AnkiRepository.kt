package com.ankidrive.app.anki

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import androidx.core.content.ContextCompat
import com.ankidrive.app.AnkiDriveApp
import org.json.JSONArray

data class DeckInfo(
    val id: Long,
    val name: String,
    val learnCount: Int,
    val reviewCount: Int,
    val newCount: Int
) {
    val totalDue: Int get() = learnCount + reviewCount + newCount

    fun displayLabel(): String {
        return if (totalDue > 0) "$name ($totalDue due)" else name
    }

    fun subtitleLabel(): String {
        return "$totalDue due ($learnCount learn, $reviewCount rev, $newCount new)"
    }
}

data class ReviewCard(
    val noteId: Long,
    val cardOrd: Int,
    val deckId: Long,
    val questionDisplay: String,
    val answerDisplay: String,
    val questionSpeech: String,
    val answerSpeech: String,
    val rawQuestion: String,
    val rawAnswer: String,
    val buttonCount: Int
)

sealed class FetchResult {
    data class Card(val card: ReviewCard, val newlySkippedCount: Int) : FetchResult()
    data class DeckComplete(val newlySkippedCount: Int) : FetchResult()
    data class Error(val message: String) : FetchResult()
}

class AnkiRepository(private val context: Context) {

    fun isAnkiDroidInstalled(): Boolean {
        return try {
            context.packageManager.getPackageInfo(AnkiContract.ANKIDROID_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun hasPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            AnkiContract.PERMISSION
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getDecks(): Result<List<DeckInfo>> {
        if (!isAnkiDroidInstalled()) {
            return Result.failure(IllegalStateException("AnkiDroid is not installed."))
        }
        if (!hasPermission()) {
            return Result.failure(SecurityException("AnkiDroid database permission not granted."))
        }

        return try {
            val decks = mutableListOf<DeckInfo>()
            context.contentResolver.query(
                AnkiContract.DECK_ALL_URI,
                null,
                null,
                null,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(AnkiContract.Deck.DECK_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(AnkiContract.Deck.DECK_NAME)
                val countsIdx = cursor.getColumnIndex(AnkiContract.Deck.DECK_COUNTS)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIdx)
                    val name = cursor.getString(nameIdx) ?: "Deck $id"
                    var learn = 0
                    var review = 0
                    var newCnt = 0
                    if (countsIdx >= 0) {
                        val rawCounts = cursor.getString(countsIdx)
                        if (!rawCounts.isNullOrBlank()) {
                            try {
                                val arr = JSONArray(rawCounts)
                                learn = arr.optInt(0, 0)
                                review = arr.optInt(1, 0)
                                newCnt = arr.optInt(2, 0)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    decks.add(DeckInfo(id, name, learn, review, newCnt))
                }
            } ?: return Result.failure(
                IllegalStateException("Could not query AnkiDroid. Enable 'AnkiDroid API' in AnkiDroid > Settings > Advanced.")
            )

            val sorted = decks.sortedWith(
                compareByDescending<DeckInfo> { it.totalDue > 0 }
                    .thenBy { it.name.lowercase() }
            )
            Result.success(sorted)
        } catch (se: SecurityException) {
            AnkiDriveApp.saveError(context, "GetDecks", se)
            Result.failure(se)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(context, "GetDecks", t)
            Result.failure(
                IllegalStateException(
                    "AnkiDroid API query failed (${t.javaClass.simpleName}: ${t.message}). Ensure 'Enable AnkiDroid API' is ON in AnkiDroid > Settings > Advanced.",
                    t
                )
            )
        }
    }

    /**
     * Returns the card at the top of AnkiDroid's queue for [deckId].
     *
     * AnkiDroid's scheduler (v3 / Rust backend) only accepts an answer for the card at the TOP of
     * its queue; answering any other card fails inside AnkiDroid with "not at top of queue" (and the
     * provider still reports success), so the card just comes straight back. We therefore never
     * present a card from further down the queue. A card we must not present (images/MathJax when
     * that setting is on, unreadable, or one the user pressed Skip on) is buried in AnkiDroid,
     * which removes it from today's queue, and we look at the new top.
     */
    fun fetchNextCard(
        deckId: Long,
        skippedKeys: MutableSet<Pair<Long, Int>>,
        skipImagesAndMathJax: Boolean
    ): FetchResult {
        if (!hasPermission()) {
            return FetchResult.Error("Missing AnkiDroid database permission.")
        }

        var newlyBuried = 0
        try {
            repeat(MAX_AUTO_BURY_PER_FETCH) {
                val top = queryTopCard(deckId)
                    ?: return FetchResult.Error("No response from AnkiDroid API. Is 'Enable AnkiDroid API' turned on?")
                if (top.isEmpty) {
                    return FetchResult.DeckComplete(newlySkippedCount = newlyBuried)
                }
                val noteId = top.noteId
                val cardOrd = top.cardOrd
                val key = noteId to cardOrd

                val qa = if (synchronized(skippedKeys) { skippedKeys.contains(key) }) null
                else loadQuestionAndAnswer(noteId, cardOrd)
                val mustSkip = qa == null || (skipImagesAndMathJax &&
                    (MedicalTextCleaner.hasImageOrMathJax(qa.first) || MedicalTextCleaner.hasImageOrMathJax(qa.second)))

                if (mustSkip) {
                    if (!buryCard(noteId, cardOrd)) {
                        return FetchResult.Error(
                            "A card with images or formulas is next and could not be set aside. " +
                                "Review it in AnkiDroid, or turn off 'Skip images/MathJax'."
                        )
                    }
                    synchronized(skippedKeys) { skippedKeys.add(key) }
                    newlyBuried++
                    return@repeat
                }

                val rawQ = qa!!.first
                val rawA = qa.second
                val qDisp = MedicalTextCleaner.cleanForDisplay(rawQ).ifBlank { "(Empty question)" }
                val aDisp = MedicalTextCleaner.cleanForDisplay(rawA).ifBlank { "(Empty answer)" }
                val qSpeech = MedicalTextCleaner.cleanForSpeech(rawQ).ifBlank { "Blank question." }
                val aSpeech = MedicalTextCleaner.cleanForSpeech(rawA).ifBlank { "Blank answer." }

                return FetchResult.Card(
                    card = ReviewCard(
                        noteId = noteId,
                        cardOrd = cardOrd,
                        deckId = deckId,
                        questionDisplay = qDisp,
                        answerDisplay = aDisp,
                        questionSpeech = qSpeech,
                        answerSpeech = aSpeech,
                        rawQuestion = rawQ,
                        rawAnswer = rawA,
                        buttonCount = top.buttonCount
                    ),
                    newlySkippedCount = newlyBuried
                )
            }
            return FetchResult.Error(
                "Set aside $MAX_AUTO_BURY_PER_FETCH image/formula cards in a row. Review the rest of this deck on your phone."
            )
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(context, "FetchNextCard", t)
            return FetchResult.Error("Error loading card (${t.javaClass.simpleName}): ${t.message ?: "unknown error"}")
        }
    }

    /** The card at the top of AnkiDroid's queue; [isEmpty] when nothing is due. */
    data class TopCard(val noteId: Long, val cardOrd: Int, val buttonCount: Int) {
        val isEmpty: Boolean get() = noteId == -1L

        companion object {
            val EMPTY = TopCard(-1L, -1, 4)
        }
    }

    /** Queries the single top-of-queue card. Returns null if AnkiDroid gave no cursor. */
    fun queryTopCard(deckId: Long): TopCard? {
        return context.contentResolver.query(
            AnkiContract.REVIEW_INFO_URI,
            null,
            "limit=?,deckID=?",
            arrayOf("1", deckId.toString()),
            null
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use TopCard.EMPTY
            val noteIdIdx = cursor.getColumnIndexOrThrow(AnkiContract.ReviewInfo.NOTE_ID)
            val ordIdx = cursor.getColumnIndexOrThrow(AnkiContract.ReviewInfo.CARD_ORD)
            val btnIdx = cursor.getColumnIndex(AnkiContract.ReviewInfo.BUTTON_COUNT)
            TopCard(
                noteId = cursor.getLong(noteIdIdx),
                cardOrd = cursor.getInt(ordIdx),
                buttonCount = if (btnIdx >= 0) cursor.getInt(btnIdx).coerceIn(2, 4) else 4
            )
        }
    }

    private fun loadQuestionAndAnswer(noteId: Long, cardOrd: Int): Pair<String, String>? {
        // First inspect raw note fields: for Basic (non-Cloze) notes, flds[0] is Question and flds[1] is Answer,
        // which cleanly excludes Extra and SourceNote fields from TTS.
        // Only valid for the first card template: ord > 0 (e.g. the reverse card of "Basic (and reversed)")
        // asks field 1 and answers with field 0, so those use the rendered card instead.
        if (cardOrd == 0) try {
            context.contentResolver.query(
                AnkiContract.noteUri(noteId),
                arrayOf(AnkiContract.Note.FLDS),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val fldsIdx = cursor.getColumnIndex(AnkiContract.Note.FLDS)
                    if (fldsIdx >= 0) {
                        val fldsRaw = cursor.getString(fldsIdx) ?: ""
                        val parts = fldsRaw.split('\u001f')
                        if (parts.size >= 2 && !CLOZE_REGEX.containsMatchIn(fldsRaw) && parts[0].isNotBlank()) {
                            return parts[0] to parts[1]
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Fall through to rendered card endpoint
        }

        // Fallback for Cloze or non-standard notes
        return try {
            context.contentResolver.query(
                AnkiContract.cardUri(noteId, cardOrd),
                null,
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val q = cursor.firstNonBlank(
                    AnkiContract.Card.QUESTION_SIMPLE,
                    AnkiContract.Card.QUESTION
                ) ?: ""
                val a = cursor.firstNonBlank(
                    AnkiContract.Card.ANSWER_PURE,
                    AnkiContract.Card.ANSWER_SIMPLE,
                    AnkiContract.Card.ANSWER
                ) ?: ""
                q to a
            }
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(context, "LoadQA", t)
            null
        }
    }

    private fun Cursor.firstNonBlank(vararg columns: String): String? {
        for (col in columns) {
            val idx = getColumnIndex(col)
            if (idx >= 0) {
                val value = getString(idx)
                if (!value.isNullOrBlank()) return value
            }
        }
        return null
    }

    enum class AnswerResult { SAVED, NOT_AT_TOP, FAILED }

    /**
     * Saves a grade, but only if the card is still at the top of AnkiDroid's queue. Otherwise
     * AnkiDroid rejects the answer internally ("not at top of queue") while still reporting
     * success, which used to make the same card come back over and over. A different card can
     * reach the top while one is being shown, e.g. a learning card whose step timer ran out.
     */
    fun answerCardIfTop(deckId: Long, noteId: Long, cardOrd: Int, ease: Int, timeTakenMs: Long): AnswerResult {
        val top = try {
            queryTopCard(deckId)
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(context, "AnswerTopCheck", t)
            null
        } ?: return AnswerResult.FAILED
        if (top.noteId != noteId || top.cardOrd != cardOrd) return AnswerResult.NOT_AT_TOP
        return if (answerCard(noteId, cardOrd, ease, timeTakenMs)) AnswerResult.SAVED else AnswerResult.FAILED
    }

    fun answerCard(noteId: Long, cardOrd: Int, ease: Int, timeTakenMs: Long): Boolean {
        return try {
            val clampedTime = timeTakenMs.coerceIn(1000L, 60_000L)
            val values = ContentValues().apply {
                put(AnkiContract.ReviewInfo.NOTE_ID, noteId)
                put(AnkiContract.ReviewInfo.CARD_ORD, cardOrd)
                put(AnkiContract.ReviewInfo.EASE, ease)
                put(AnkiContract.ReviewInfo.TIME_TAKEN, clampedTime)
            }
            context.contentResolver.update(AnkiContract.REVIEW_INFO_URI, values, null, null) > 0
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(context, "AnswerCard", t)
            false
        }
    }

    fun buryCard(noteId: Long, cardOrd: Int): Boolean {
        return try {
            // BURY is mutually exclusive with EASE and TIME_TAKEN
            val values = ContentValues().apply {
                put(AnkiContract.ReviewInfo.NOTE_ID, noteId)
                put(AnkiContract.ReviewInfo.CARD_ORD, cardOrd)
                put(AnkiContract.ReviewInfo.BURY, 1)
            }
            context.contentResolver.update(AnkiContract.REVIEW_INFO_URI, values, null, null) > 0
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(context, "BuryCard", t)
            false
        }
    }

    private companion object {
        val CLOZE_REGEX = Regex("""\{\{c\d+::""")
        const val MAX_AUTO_BURY_PER_FETCH = 200
    }
}
