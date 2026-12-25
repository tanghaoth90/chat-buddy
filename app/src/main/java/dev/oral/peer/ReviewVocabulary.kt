package dev.oral.peer

import org.json.JSONArray
import java.util.Locale

internal const val REVIEW_VOCABULARY_MARKER = "<<<REVIEW_VOCABULARY>>>"
internal const val GLOSSARY_EXPRESSION_LIMIT = 240
private val spaces = Regex("\\s+")
private val referenceCue = Regex(
    "(?i)想记|记下来|这个词|这个表达|怎么用|怎么说|什么意思|举个例子|what does|what do you mean|" +
        "how (?:do|can|would|should) (?:i|you|we) (?:say|use|express|phrase)|" +
        "(?:that|this) (?:word|phrase|expression)|say .+ in English|(?:an|another) example|want to (?:remember|learn)",
)
internal fun normalizeExpressionSpacing(text: String) = text.trim().replace(spaces, " ")
internal data class ReviewResult(val body: String, val vocabulary: List<String>, val vocabularyParsed: Boolean)

// The model judges interest; the app only accepts candidates grounded in actual turns.
internal fun parseReviewVocabulary(text: String, history: List<Turn>): ReviewResult {
    // Match a standalone delimiter; normal Markdown is kept intact when no trailer is provided.
    val split = Regex("(?m)^${Regex.escape(REVIEW_VOCABULARY_MARKER)}[ \\t]*\\r?$").findAll(text).lastOrNull()
        ?: return ReviewResult(text.trim(), emptyList(), false)
    val body = text.substring(0, split.range.first).trim()
    val candidates = runCatching { JSONArray(text.substring(split.range.last + 1).trim()) }.getOrNull()
        ?: return ReviewResult(body, emptyList(), false)
    val accepted = (0 until minOf(candidates.length(), 24)).mapNotNull { index ->
        val item = candidates.optJSONObject(index) ?: return@mapNotNull null
        val expression = (item.opt("expression") as? String)?.trim().orEmpty()
        val quote = (item.opt("quote") as? String)?.trim().orEmpty()
        if (expression.length !in 1..GLOSSARY_EXPRESSION_LIMIT || expression.none { it in 'a'..'z' || it in 'A'..'Z' } || quote.isBlank()) return@mapNotNull null
        val userIndex = (item.opt("user_turn") as? Int)?.minus(1) ?: return@mapNotNull null
        val sourceIndex = (item.opt("source_turn") as? Int)?.minus(1) ?: return@mapNotNull null
        val user = history.getOrNull(userIndex) ?: return@mapNotNull null
        val source = history.getOrNull(sourceIndex) ?: return@mapNotNull null
        val normalizedQuote = reviewText(quote)
        if (user.role != "user" || !reviewText(user.text).contains(normalizedQuote)) return@mapNotNull null
        // A Chinese character can immediately follow an English word in mixed-language chat.
        val needle = Regex("(?<![a-z0-9])${Regex.escape(reviewText(expression))}(?![a-z0-9])")
        if (needle.containsMatchIn(normalizedQuote)) return@mapNotNull expression
        if (source.role != "assistant" || kotlin.math.abs(sourceIndex - userIndex) != 1) return@mapNotNull null
        // Require an explicit language-learning cue for references that omit the expression.
        expression.takeIf { referenceCue.containsMatchIn(normalizedQuote) && needle.containsMatchIn(reviewText(source.text)) }
    }
    return ReviewResult(body, accepted, true)
}

private fun reviewText(text: String) = normalizeExpressionSpacing(text).lowercase(Locale.ROOT).replace('’', '\'')
