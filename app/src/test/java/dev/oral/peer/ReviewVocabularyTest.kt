package dev.oral.peer

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ReviewVocabularyTest {
    private val history = listOf(
        Turn("assistant", "You can say: I’ll swing by later. No hassle."),
        Turn("user", "How do I use ‘swing by’?"),
        Turn("user", "这个‘顺路送一下’怎么说？"),
        Turn("assistant", "I can drop you off on the way."),
    )

    private fun item(expression: String, user: Int, quote: String, source: Int) =
        json("expression" to expression, "user_turn" to user, "quote" to quote, "source_turn" to source)

    private fun parse(vararg candidates: Any) = parseReviewVocabulary(
        "## 复盘\n值得练的表达。\n$REVIEW_VOCABULARY_MARKER\n${JSONArray(candidates.toList())}", history,
    )

    @Test fun keepsMarkdownSeparateAndAcceptsGroundedExpressions() {
        val result = parse(item("swing by", 2, "How do I use ‘swing by’?", 1),
            item("drop you off", 3, "这个‘顺路送一下’怎么说？", 4))
        assertEquals("## 复盘\n值得练的表达。", result.body)
        assertTrue(result.vocabularyParsed)
        assertEquals(listOf("swing by", "drop you off"), result.vocabulary)
    }

    @Test fun rejectsInventedWordsQuotesAndUnrelatedSourceTurns() {
        val result = parse(item("swing", 1, "You can say", 1),
            item("swing by", 2, "I want to memorize this", 1),
            item("new phrase", 2, "How do I use", 1),
            item("hassle", 3, "怎么说？", 1),
            item("ass", 2, "How do I use", 1),
            item("swing by", 99, "How do I use", 1))
        assertTrue(result.vocabularyParsed)
        assertTrue(result.vocabulary.isEmpty())
    }

    @Test fun anOrdinaryFollowUpQuestionDoesNotGroundAnUnmentionedWord() {
        val turns = listOf(Turn("assistant", "No hassle at all."), Turn("user", "When did you get there?"))
        val candidate = item("hassle", 2, "When did you get there?", 1)
        val result = parseReviewVocabulary("## 复盘\n$REVIEW_VOCABULARY_MARKER\n${JSONArray(listOf(candidate))}", turns)
        assertTrue(result.vocabularyParsed)
        assertTrue(result.vocabulary.isEmpty())
    }

    @Test fun mapsImperfectLearnerReproductionToAssistantCanonicalForm() {
        val turns = listOf(
            Turn("assistant", "A ride-hailing car is common there."),
            Turn("user", "I took a ride Hailing car home."),
            Turn("assistant", "The ticket got clipped at the gate."),
            Turn("user", "So what is clip?"),
        )
        val result = parseReviewVocabulary(
            "## 复盘\n$REVIEW_VOCABULARY_MARKER\n" +
                JSONArray(
                    listOf(
                        item("ride-hailing car", 2, "I took a ride Hailing car home.", 1),
                        item("clipped", 4, "So what is clip?", 3),
                    ),
                ),
            turns,
        )
        assertEquals(listOf("ride-hailing car", "clipped"), result.vocabulary)
    }

    @Test fun rejectsCanonicalExpressionThatIsNotGroundedInAssistantReply() {
        val turns = listOf(
            Turn("assistant", "Yeah, that works."),
            Turn("user", "I took a ride Hailing car home."),
        )
        val candidate = item("ride-hailing car", 2, "I took a ride Hailing car home.", 1)
        val result = parseReviewVocabulary(
            "## 复盘\n$REVIEW_VOCABULARY_MARKER\n${JSONArray(listOf(candidate))}",
            turns,
        )
        assertTrue(result.vocabularyParsed)
        assertTrue(result.vocabulary.isEmpty())
    }

    @Test fun acceptsStrongInterestReferenceFromAFewTurnsBack() {
        val turns = listOf(
            Turn("assistant", "I upgraded the seat out of my own pocket."),
            Turn("user", "Uh-huh."),
            Turn("assistant", "It was worth it."),
            Turn("user", "Interesting expression."),
        )
        val result = parseReviewVocabulary(
            "## 复盘\n$REVIEW_VOCABULARY_MARKER\n" +
                JSONArray(listOf(item("out of my own pocket", 4, "Interesting expression.", 1))),
            turns,
        )
        assertEquals(listOf("out of my own pocket"), result.vocabulary)
    }

    @Test fun stripsTrailerWhenDisplayingAnOlderSavedReview() {
        assertEquals(
            "## 复盘",
            reviewDisplayBody("## 复盘\n$REVIEW_VOCABULARY_MARKER\n[]"),
        )
    }

    @Test fun noInterestAndMalformedTrailerDoNotProduceVocabulary() {
        assertTrue(parse().vocabularyParsed)
        assertTrue(parse().vocabulary.isEmpty())
        val malformed = parseReviewVocabulary("## 复盘\n$REVIEW_VOCABULARY_MARKER\n[error", history)
        assertEquals("## 复盘", malformed.body)
        assertFalse(malformed.vocabularyParsed)
        assertTrue(malformed.vocabulary.isEmpty())
        assertFalse(parseReviewVocabulary("## 复盘", history).vocabularyParsed)
    }
}
