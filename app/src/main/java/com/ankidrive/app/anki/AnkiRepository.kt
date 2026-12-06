package com.ankidrive.app.anki

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import androidx.core.content.ContextCompat
import com.ankidrive.app.AnkiDriveApp
import org.json.JSONArray
import kotlin.math.min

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

    fun fetchNextCard(
        deckId: Long,
        skippedKeys: MutableSet<Pair<Long, Int>>,
        skipImagesAndMathJax: Boolean
    ): FetchResult {
        if (!hasPermission()) {
            return FetchResult.Error("Missing AnkiDroid database permission.")
        }

        var totalNewlySkipped = 0
        // AnkiDroid returns the next `limit` due cards in scheduler order. If every row in the window
        // was skipped (manually, or auto-skipped for images/MathJax) the deck is NOT necessarily
        // finished, so widen the window and try again rather than reporting "deck complete".
        while (true) {
            val skippedBefore = synchronized(skippedKeys) { skippedKeys.size }
            val limit = min(MAX_FETCH_LIMIT, skippedBefore + 10)
            val pass = fetchNextCardOnce(deckId, skippedKeys, skipImagesAndMathJax, limit)
            when (pass) {
                is PassResult.Done -> {
                    val res = pass.result
                    totalNewlySkipped += pass.newlySkipped
                    return when (res) {
                        is FetchResult.Card -> res.copy(newlySkippedCount = totalNewlySkipped)
                        is FetchResult.DeckComplete -> res.copy(newlySkippedCount = totalNewlySkipped)
                        is FetchResult.Error -> res
                    }
                }
                is PassResult.WindowExhausted -> {
                    totalNewlySkipped += pass.newlySkipped
                    val skippedAfter = synchronized(skippedKeys) { skippedKeys.size }
                    if (limit >= MAX_FETCH_LIMIT || skippedAfter <= skippedBefore) {
                        return FetchResult.Error(
                            "Too many cards skipped this session to find the next one. Review the rest on your phone."
                        )
                    }
                }
            }
        }
    }

    private sealed class PassResult {
        data class Done(val result: FetchResult, val newlySkipped: Int) : PassResult()
        data class WindowExhausted(val newlySkipped: Int) : PassResult()
    }

    private fun fetchNextCardOnce(
        deckId: Long,
        skippedKeys: MutableSet<Pair<Long, Int>>,
        skipImagesAndMathJax: Boolean,
        limit: Int
    ): PassResult {
        var newlySkipped = 0
        val skippedSnapshot = synchronized(skippedKeys) { skippedKeys.toSet() }
        var rowsSeen = 0

        return try {
            context.contentResolver.query(
                AnkiContract.REVIEW_INFO_URI,
                null,
                "limit=?,deckID=?",
                arrayOf(limit.toString(), deckId.toString()),
                null
            )?.use { cursor ->
                val noteIdIdx = cursor.getColumnIndexOrThrow(AnkiContract.ReviewInfo.NOTE_ID)
                val ordIdx = cursor.getColumnIndexOrThrow(AnkiContract.ReviewInfo.CARD_ORD)
                val btnIdx = cursor.getColumnIndex(AnkiContract.ReviewInfo.BUTTON_COUNT)

                while (cursor.moveToNext()) {
                    rowsSeen++
                    val noteId = cursor.getLong(noteIdIdx)
                    val cardOrd = cursor.getInt(ordIdx)
                    val key = noteId to cardOrd
                    if (skippedSnapshot.contains(key)) {
                        continue
                    }

                    val buttonCount = if (btnIdx >= 0) cursor.getInt(btnIdx).coerceIn(2, 4) else 4
                    val qa = loadQuestionAndAnswer(noteId, cardOrd)
                    if (qa == null) {
                        // Unreadable card: skip it for this session so it can't block the queue.
                        synchronized(skippedKeys) { skippedKeys.add(key) }
                        newlySkipped++
                        continue
                    }
                    val rawQ = qa.first
                    val rawA = qa.second

                    if (skipImagesAndMathJax &&
                        (MedicalTextCleaner.hasImageOrMathJax(rawQ) || MedicalTextCleaner.hasImageOrMathJax(rawA))
                    ) {
                        synchronized(skippedKeys) { skippedKeys.add(key) }
                        newlySkipped++
                        continue
                    }

                    val qDisp = MedicalTextCleaner.cleanForDisplay(rawQ).ifBlank { "(Empty question)" }
                    val aDisp = MedicalTextCleaner.cleanForDisplay(rawA).ifBlank { "(Empty answer)" }
                    val qSpeech = MedicalTextCleaner.cleanForSpeech(rawQ).ifBlank { "Blank question." }
                    val aSpeech = MedicalTextCleaner.cleanForSpeech(rawA).ifBlank { "Blank answer." }

                    return PassResult.Done(FetchResult.Card(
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
                            buttonCount = buttonCount
                        ),
                        newlySkippedCount = newlySkipped
                    ), newlySkipped)
                }

                if (rowsSeen >= limit) {
                    // Window full of skipped cards: there may be more due cards beyond it.
                    PassResult.WindowExhausted(newlySkipped)
                } else {
                    PassResult.Done(FetchResult.DeckComplete(newlySkippedCount = newlySkipped), newlySkipped)
                }
            } ?: PassResult.Done(
                FetchResult.Error("No response from AnkiDroid API. Is 'Enable AnkiDroid API' turned on?"),
                newlySkipped
            )
        } catch (t: Throwable) {
            AnkiDriveApp.saveError(context, "FetchNextCard", t)
            PassResult.Done(
                FetchResult.Error("Error loading card (${t.javaClass.simpleName}): ${t.message ?: "unknown error"}"),
                newlySkipped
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
        const val MAX_FETCH_LIMIT = 500
    }
}
