package docre.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** GBNF grammars that force the model to reply in the exact JSON shape we parse. */
object Grammars {
    const val COMMON = """
string ::= "\"" ( [^"\\\x7F\x00-\x1F] | "\\" ( ["\\/bfnrt] | "u" [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] ) )* "\""
ws ::= [ \t\n]?
"""
    const val TEXT_ANSWER = """root ::= "{" ws "\"status\":" ws status "," ws "\"answer\":" ws string "," ws "\"sources\":" ws "[" ws ( num ( "," ws num )* )? ws "]" ws "}"
status ::= "\"found\"" | "\"inferred\"" | "\"partly\"" | "\"not_found\""
num ::= [1-9] [0-9]?""" + COMMON

}

private val json = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun parseObject(s: String): JsonObject? = runCatching {
    json.parseToJsonElement(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1)).jsonObject
}.getOrNull()

/** Answers from text passages of one document, then checks the answer against those passages. */
class TextAnswerer(private val llm: Llm) {
    companion object {
        val SYSTEM = """
You answer a question using ONLY the numbered passages from one document. Never use outside knowledge.
Reply in JSON with:
- status: "found" if the passages state the answer; "inferred" if it clearly follows from the passages but is not stated in words; "partly" if they answer only part of the question; "not_found" if they do not contain the answer.
- answer: a short, direct answer in plain English, using the passages' own words. Copy names and numbers exactly as written. Empty if not_found.
- sources: the numbers of the passages you used.
""".trim()
    }

    fun answer(docName: String, question: String, passages: List<Chunk>, previous: String? = null): AnswerCard {
        if (passages.isEmpty()) return AnswerCard(docName, Status.NOT_FOUND, "", missing = "Nothing in this document matches the question.")
        val user = buildString {
            append("Passages:\n")
            passages.forEachIndexed { i, p -> append("[${i + 1}] (${p.location}) ${p.text}\n\n") }
            previous?.let { append("Earlier in this conversation: $it\n") }
            append("Question: $question")
        }
        val raw = llm.complete(SYSTEM, user, Grammars.TEXT_ANSWER, 300)
        val obj = parseObject(raw) ?: return AnswerCard(docName, Status.NOT_FOUND, "", missing = "The model's reply could not be read.")
        val status = obj["status"]?.jsonPrimitive?.contentOrNull
        val answer = obj["answer"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val sources = runCatching { obj["sources"]!!.jsonArray.mapNotNull { it.jsonPrimitive.intOrNull } }.getOrDefault(emptyList())
            .filter { it in 1..passages.size }.distinct().map { passages[it - 1] }
        val card = Verifier.check(docName, question, status, answer, sources.ifEmpty { passages })
        return Verifier.confirm(llm, card, question, sources.ifEmpty { passages })
    }
}

/**
 * Checks a model answer against the passages it claims to use. Quotes are picked by code from the
 * passages (so they are always verbatim), and the label is downgraded when support is weak.
 */
object Verifier {
    fun check(docName: String, question: String, modelStatus: String?, answer: String, sources: List<Chunk>): AnswerCard {
        if (modelStatus == "not_found" || answer.isBlank() || modelStatus == null)
            return AnswerCard(docName, Status.NOT_FOUND, "", missing = "The document does not seem to answer this.")

        val sourceText = sources.joinToString(" ") { it.text }
        val sourceTerms = Text.terms(sourceText).toSet()
        val answerTerms = Text.terms(answer).toSet()
        val support = if (answerTerms.isEmpty()) 1.0 else answerTerms.count { it in sourceTerms }.toDouble() / answerTerms.size

        val numbers = Regex("\\d[\\d,]*(\\.\\d+)?").findAll(answer).map { it.value.replace(",", "") }.toSet()
        val sourceNumbers = Regex("\\d[\\d,]*(\\.\\d+)?").findAll(sourceText).map { it.value.replace(",", "") }.toSet()
        val unconfirmed = numbers.filter { it !in sourceNumbers }

        val quotes = bestQuotes(answer, question, sources)
        var status = when (modelStatus) { "found" -> Status.FOUND; "inferred" -> Status.INFERRED; else -> Status.PARTLY }
        var missing: String? = null
        if (status == Status.FOUND && (support < 0.5 || quotes.isEmpty())) status = Status.INFERRED
        if (support < 0.2 && answerTerms.size >= 3) {
            return AnswerCard(docName, Status.NOT_FOUND, "", missing = "An answer was drafted but the document does not back it, so it is not shown.")
        }
        if (unconfirmed.isNotEmpty()) {
            status = Status.PARTLY
            missing = "These numbers could not be found in the document: ${unconfirmed.joinToString(", ")}"
        }
        if (status == Status.PARTLY && missing == null) missing = "The document answers only part of the question."
        return AnswerCard(docName, status, answer, quotes, missing = missing,
            howWorkedOut = if (status == Status.INFERRED) "Worked out from the quoted text; the document does not say it in these words." else null)
    }

    private val CHECK_SYSTEM = """
You check an answer against passages from a document. Reply "yes" if the passages say what the answer says (same meaning, no added facts), "partly" if they back only part of it, or "no" if they do not back it or it contradicts them.
""".trim()

    /**
     * A second, simpler question to the model: do these passages really say this? Word overlap cannot
     * catch "son of Sita" vs "husband of Sita"; this check can. Answers that fail are withheld.
     */
    fun confirm(llm: Llm, card: AnswerCard, question: String, sources: List<Chunk>): AnswerCard {
        if (card.status == Status.NOT_FOUND) return card
        val user = "Passages:\n" + sources.take(3).joinToString("\n\n") { it.text } +
            "\n\nQuestion: $question\nAnswer to check: ${card.answer}\nDo the passages back this answer?"
        val verdict = runCatching { llm.complete(CHECK_SYSTEM, user, "root ::= \"yes\" | \"partly\" | \"no\"", 3).trim() }.getOrDefault("yes")
        return when (verdict) {
            "no" -> AnswerCard(card.docName, Status.NOT_FOUND, "", missing = "An answer was drafted but the document does not back it, so it is not shown.")
            "partly" -> card.copy(status = Status.PARTLY, missing = card.missing ?: "Only part of this answer is backed by the document.")
            else -> card
        }
    }

    /** The sentences (max 2) that share the most words with the answer, weighted above the question. */
    private fun bestQuotes(answer: String, question: String, sources: List<Chunk>): List<Quote> {
        val a = Text.terms(answer).toSet(); val q = Text.terms(question).toSet()
        return sources.flatMap { c -> Text.sentences(c.text.replace('\n', ' ')).map { s -> Triple(s, c.location, Text.terms(s).toSet()) } }
            .map { (s, loc, t) -> Triple(s, loc, 2.0 * t.count { it in a } + t.count { it in q }) }
            .filter { it.third >= 2.0 && it.first.length <= 600 }
            .sortedByDescending { it.third }
            .take(2)
            .map { Quote(it.first, it.second) }
    }
}
