package docre.engine

/**
 * Part 6 (checker): decides whether the answer finder's pick in one passage may be shown, and how.
 * Kept = the model prefers it to "no answer" and its sentence holds the question's key words.
 * Direct match = kept, strong, and the right kind of answer ("who" -> a name, "how many" -> a number,
 * "when" -> a date). Everything kept but not Direct is a Related match.
 */
class Checker(
    /** A pick must beat the model's "no answer" score by this factor. */
    private val nullRatio: Double = 1.0,
    /** Share of the question's key words that the sentence (with the one before it) must hold. */
    private val minCover: Double = 0.34,
    /** Score needed, with the right kind of answer, for a Direct match. */
    private val directScore: Double = 0.35,
    /**
     * "Why" and "how" answers are whole clauses that this model often scores below "no answer". Such a pick is
     * still kept as Related when it reaches this share of the "no answer" score and its sentence holds half
     * the question's key words.
     */
    private val relatedRatio: Double = 0.01,
    private val relatedCover: Double = 0.5,
) {
    data class Verdict(val kept: Boolean, val direct: Boolean, val why: String)

    companion object {
        /** A sentence opening with a link word, or with he/she/it… in its first words, needs the sentence before it. */
        private val NEEDS_BEFORE = Regex("^[\"'‘“(]?(however|but|also|therefore|thus|so|then|this|that|these|those)\\b|^(\\S+\\s+){0,5}(he|she|it|they|his|her|its|their|him|them)\\b", RegexOption.IGNORE_CASE)

        /** The sentence to show for a pick at [start, end) in [text]: its own sentence, plus the one before when needed. */
        fun shownSentence(text: String, start: Int, end: Int): String {
            val own = sentenceAround(text, start, end)
            val withBefore = sentenceAround(text, start, end, before = 1)
            return if (NEEDS_BEFORE.containsMatchIn(own) && withBefore != own) withBefore else own
        }

        /** Why [answer] is the wrong kind of answer for [question], or null if it fits. */
        fun kindProblem(question: String, answer: String): String? {
            val q = question.lowercase().trim()
            val qTerms = Text.terms(question).toSet()
            val aTerms = Text.terms(answer)
            if (aTerms.isNotEmpty() && aTerms.all { it in qTerms }) return "answer only repeats the question"
            val hasNumber = Regex("\\d|\\b(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|twenty|thirty|forty|fifty|hundred|thousand|dozen|several|many|few)\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer)
            val hasDate = Regex("\\b(1[0-9]{3}|20[0-9]{2})\\b|\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\b|\\b(century|age|year|day|night|morning|evening|spring|summer|winter|autumn|monsoon|before|after|during|when|until)\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer)
            val hasName = Regex("\\b[A-Z][a-z]+").containsMatchIn(answer)
            return when {
                Regex("^(how many|how much|how old|how long|what number|what percentage)\\b").containsMatchIn(q) && !hasNumber -> "asked for a number, answer has none"
                Regex("^(when|what year|in what year|which year|what date|on what date)\\b").containsMatchIn(q) && !hasDate && !hasNumber -> "asked when, answer has no date or time"
                Regex("^(who|whom|whose)\\b").containsMatchIn(q) && !hasName -> "asked who, answer names no one"
                else -> null
            }
        }

        /** Share of the question's key words (stemmed; a shared 4-letter start counts, e.g. child/childhood) found in [sentence]. */
        fun cover(question: String, sentence: String): Double {
            val q = Text.terms(question).distinct()
            if (q.isEmpty()) return 1.0
            val s = Text.terms(sentence).toSet()
            return q.count { t -> t in s || s.any { w -> t.length >= 4 && w.length >= 4 && (w.startsWith(t.take(5)) || t.startsWith(w.take(5))) } }.toDouble() / q.size
        }

        /** The sentence (or sentences) of [text] that contain the span. */
        fun sentenceAround(text: String, start: Int, end: Int, before: Int = 0): String {
            val bounds = Regex("(?<=[.!?])\\s+(?=[\"'‘“(\\[]?[A-Z0-9])|\\n+").findAll(text).map { it.range.first to it.range.last + 1 }.toList()
            val prior = bounds.filter { it.second <= start }
            val s = prior.getOrNull(prior.size - 1 - before)?.second ?: 0
            val e = bounds.firstOrNull { it.first >= end }?.first ?: text.length
            return text.substring(s, e).trim()
        }
    }

    fun judge(question: String, span: ExtractiveReader.Span, passage: String): Verdict {
        val context = sentenceAround(passage, span.start, span.end, before = 1)
        val beatsNull = nullRatio <= 0 || span.score > span.noAnswer * nullRatio
        val c = cover(question, context)
        val kind = kindProblem(question, span.text.trim())
        val closeToNull = !beatsNull && span.noAnswer > 0 && span.score / span.noAnswer >= relatedRatio && c >= relatedCover
        val kept = (beatsNull && c >= minCover) || closeToNull
        val direct = beatsNull && kept && span.score >= directScore && kind == null
        val why = when {
            closeToNull -> "related: model leans to 'no answer' (%.3f vs %.2f) but the sentence fits".format(span.score, span.noAnswer)
            !beatsNull -> "dropped: model prefers 'no answer' (%.3f vs %.2f)".format(span.score, span.noAnswer)
            c < minCover -> "dropped: sentence lacks the question's key words (%.0f%%)".format(c * 100)
            span.score < directScore -> "related: weak pick %.2f".format(span.score)
            kind != null -> "related: $kind"
            else -> "direct: score %.2f".format(span.score)
        }
        return Verdict(kept, direct, why)
    }
}
