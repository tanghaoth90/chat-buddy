package dev.oral.peer

import org.json.JSONArray
import java.util.Locale
import kotlin.math.abs

internal const val REVIEW_VOCABULARY_MARKER = "<<<REVIEW_VOCABULARY>>>"
internal const val GLOSSARY_EXPRESSION_LIMIT = 240
private val spaces = Regex("\\s+")
private val tokenRegex = Regex("[a-z0-9]+")

// Explicit language-learning questions. A nearby assistant message can ground the expression.
private val learningCue = Regex(
    "(?i)想记|记下来|是什么|是啥|啥意思|啥是|啥叫|怎么用|怎么说|怎么念|什么意思|什么区别|举个例子|" +
        "what(?:'s| is| are| was| does| do| did)|what do you mean|" +
        "how (?:do|can|would|should|to)|" +
        "(?:that|this) (?:word|phrase|expression)|say .+ in English|(?:an|another) example|" +
        "is that (?:a |the )?(?:proper|right|correct)|can i say|can i use|do i say|why is",
)

// Strong meta signals can refer to an answer a few turns earlier, not only the immediately previous one.
private val strongInterestCue = Regex(
    "(?i)想记|记下来|记住|记忆|有用|重点|值得学|useful|remember|memorize|" +
        "want to (?:remember|learn)|love this (?:expression|phrase|word)|" +
        "interesting (?:expression|phrase|word)|important and useful|" +
        "good (?:expression|phrase)|nice (?:expression|phrase)|give me more",
)

internal fun normalizeExpressionSpacing(text: String) = text.trim().replace(spaces, " ")

internal data class ReviewResult(
    val body: String,
    val vocabulary: List<String>,
    val vocabularyParsed: Boolean,
    val candidateCount: Int = 0,
)

private val markerLine = Regex(
    "(?m)^${Regex.escape(REVIEW_VOCABULARY_MARKER)}[ \\t]*\\r?$",
)

private fun splitReviewTrailer(text: String): Pair<String, String>? {
    val marker = markerLine.findAll(text).lastOrNull() ?: return null
    return text.substring(0, marker.range.first).trim() to
        text.substring(marker.range.last + 1).trim()
}

// Old review files were saved before trailer stripping existed; opening them must not show JSON.
internal fun reviewDisplayBody(text: String): String =
    splitReviewTrailer(text)?.first ?: text.trim()

// The model judges interest; the app only accepts candidates grounded in actual turns.
internal fun parseReviewVocabulary(text: String, history: List<Turn>): ReviewResult {
    val (body, trailer) = splitReviewTrailer(text)
        ?: return ReviewResult(text.trim(), emptyList(), false)

    val jsonText = trailer.let {
        val start = it.indexOf('[')
        val end = it.lastIndexOf(']')
        if (start >= 0 && end > start) it.substring(start, end + 1) else it
    }
    val candidates = runCatching { JSONArray(jsonText) }.getOrNull()
        ?: return ReviewResult(body, emptyList(), false)

    val accepted = (0 until minOf(candidates.length(), 24)).mapNotNull { index ->
        val item = candidates.optJSONObject(index) ?: return@mapNotNull null
        val expression = (item.opt("expression") as? String)?.trim().orEmpty()
        val quote = (item.opt("quote") as? String)?.trim().orEmpty()
        val expressionTokens = tokens(expression)
        val quoteTokens = tokens(quote)
        if (expression.length !in 1..GLOSSARY_EXPRESSION_LIMIT ||
            expression.none { it in 'a'..'z' || it in 'A'..'Z' } ||
            expressionTokens.isEmpty() || quote.isBlank()
        ) {
            return@mapNotNull null
        }

        val userIndex = item.optInt("user_turn", -1) - 1
        val user = history.getOrNull(userIndex) ?: return@mapNotNull null
        val normalizedQuote = reviewText(quote)
        val quoteGrounded = normalizedQuote in reviewText(user.text) ||
            containsTokenSequence(tokens(user.text), quoteTokens, fuzzy = false)
        if (user.role != "user" || !quoteGrounded) return@mapNotNull null

        val strongSignal = strongInterestCue.containsMatchIn(quote)
        val explicitInterest = strongSignal || learningCue.containsMatchIn(quote)

        // A reproduction attempt can be malformed by ASR or learner grammar. It is still only an
        // interest signal; the canonical saved expression is grounded in an assistant turn below.
        val reproductionAttempt =
            containsTokenSequence(quoteTokens, expressionTokens, fuzzy = true)
        if (!explicitInterest && !reproductionAttempt) return@mapNotNull null

        val sourceIndex = item.optInt("source_turn", -1) - 1
        val window = if (strongSignal) 4 else 1
        fun groundedAt(index: Int): Boolean {
            val source = history.getOrNull(index) ?: return false
            return source.role == "assistant" &&
                abs(index - userIndex) <= window &&
                containsTokenSequence(tokens(source.text), expressionTokens, fuzzy = true)
        }

        val sourceGrounded = groundedAt(sourceIndex) ||
            ((userIndex - window).coerceAtLeast(0)..(userIndex + window).coerceAtMost(history.lastIndex))
                .any(::groundedAt)
        if (sourceGrounded) expression else null
    }

    return ReviewResult(body, accepted, true, candidates.length())
}

private fun reviewText(text: String): String =
    normalizeExpressionSpacing(text).lowercase(Locale.ROOT).replace("’", "'")

private fun tokens(text: String): List<String> = tokenRegex.findAll(reviewText(text)).map { it.value }.toList()

private fun containsTokenSequence(
    haystack: List<String>,
    needle: List<String>,
    fuzzy: Boolean,
): Boolean {
    if (needle.isEmpty() || haystack.size < needle.size) return false
    for (start in 0..haystack.size - needle.size) {
        if (needle.indices.all { offset ->
                tokenMatches(haystack[start + offset], needle[offset], fuzzy)
            }
        ) {
            return true
        }
    }
    return false
}

private fun tokenMatches(left: String, right: String, fuzzy: Boolean): Boolean {
    if (left == right) return true
    if (!fuzzy) return false
    if (stem(left) == stem(right)) return true
    if (left.length >= 4 && right.length >= 4 && oneEditApart(left, right)) return true

    // clip/clipped, finger/fingers-like spoken inflections. The length cap avoids accepting a
    // long unrelated word merely because it shares a prefix.
    val shorter = if (left.length <= right.length) left else right
    val longer = if (left.length <= right.length) right else left
    return shorter.length >= 4 && longer.startsWith(shorter) && longer.length - shorter.length <= 3
}

// Matching-only light normalization. Saved phrases still use the model's canonical source span.
private fun stem(word: String): String {
    var result = word
    when {
        result.length > 4 && result.endsWith("ies") -> {
            result = result.drop(3) + "y"
        }
        result.length > 4 && (result.endsWith("ing") || result.endsWith("ed")) -> {
            result = result.drop(3)
            if (result.length >= 3 && result.last() == result[result.length - 2]) {
                result = result.dropLast(1)
            }
        }
        result.length > 3 && result.endsWith("es") -> result = result.drop(2)
        result.length > 3 && result.endsWith("s") -> result = result.drop(1)
    }
    return result
}

private fun oneEditApart(left: String, right: String): Boolean {
    if (abs(left.length - right.length) > 1) return false
    var i = 0
    var j = 0
    var edits = 0
    while (i < left.length && j < right.length) {
        if (left[i] == right[j]) {
            i++
            j++
            continue
        }
        if (++edits > 1) return false
        when {
            left.length > right.length -> i++
            right.length > left.length -> j++
            else -> {
                i++
                j++
            }
        }
    }
    if (i < left.length || j < right.length) edits++
    return edits <= 1
}
