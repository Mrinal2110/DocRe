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
    /** Evidence first, then the answer: the model must copy the sentences it relies on. */
    /** Not found, or an answer that must carry 1-3 sentences copied from the passages. */
    const val TEXT_ANSWER = """root ::= "{" ws "\"status\":" ws ( nf | ans ) ws "}"
nf ::= "\"not_found\""
ans ::= status "," ws "\"quotes\":" ws "[" ws quote ( "," ws quote ){0,2} ws "]" "," ws "\"answer\":" ws string
quote ::= "{" ws "\"passage\":" ws num "," ws "\"text\":" ws string ws "}"
status ::= "\"found\"" | "\"inferred\"" | "\"partly\""
num ::= [1-9] [0-9]?""" + COMMON

}

private val json = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun parseObject(s: String): JsonObject? = runCatching {
    json.parseToJsonElement(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1)).jsonObject
}.getOrNull()

/** Answers from text passages of one document, then checks the answer against those passages in code. */
class TextAnswerer(private val llm: Llm) {
    companion object {
        val SYSTEM = """
You answer a question using ONLY the numbered passages from one document. Never use outside knowledge.
Reply in JSON:
- status: "found" if the passages state the answer; "inferred" if it clearly follows from them but is not said in words; "partly" if they answer only part of the question; "not_found" if the passages do not contain the answer.
- quotes: 1 to 3 sentences copied word for word from the passages that contain the answer, each with its passage number.
- answer: a short, direct answer that uses the words of the quotes. Copy names and numbers exactly.
If the passages do not mention what is asked, reply not_found. Do not guess.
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
        val raw = llm.complete(SYSTEM, user, Grammars.TEXT_ANSWER, 400)
        val obj = parseObject(raw) ?: return AnswerCard(docName, Status.NOT_FOUND, "", missing = "The model's reply could not be read.")
        val status = obj["status"]?.jsonPrimitive?.contentOrNull
        val answer = obj["answer"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val quotes = runCatching {
            obj["quotes"]!!.jsonArray.mapNotNull { q ->
                val o = q.jsonObject
                val n = o["passage"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val t = o["text"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                passages.getOrNull(n - 1)?.let { it to t }
            }
        }.getOrDefault(emptyList())
        return Verifier.check(docName, status, answer, quotes)
    }
}

/**
 * Checks an answer in code, never by asking the model. Every quote must really be in the document
 * (a near-copy is replaced by the document's own sentence), and the answer's names, numbers and
 * key words must be found in those quotes. Answers that are not backed this way are withheld.
 */
object Verifier {
    private fun norm(s: String) = Text.words(s).joinToString(" ")

    /** Finds the document sentence the model meant to copy, or null if it is not in the passage. */
    fun locate(passage: Chunk, quote: String): Quote? {
        val q = norm(quote)
        if (q.length < 8) return null
        val sentences = Text.sentences(passage.text.replace('\n', ' '))
        // Exact copy (ignoring case and punctuation): return the matching document sentence(s).
        if (norm(passage.text).contains(q)) {
            val hit = sentences.filter { norm(it).contains(q) || q.contains(norm(it)) }
            return Quote(if (hit.isNotEmpty()) hit.joinToString(" ") else quote.trim(), passage.location)
        }
        // Near copy: the sentence sharing at least 80% of the quote's words.
        val qw = Text.words(quote).toSet()
        val best = sentences.maxByOrNull { s -> Text.words(s).toSet().count { it in qw } } ?: return null
        val overlap = Text.words(best).toSet().count { it in qw }.toDouble() / qw.size
        return if (overlap >= 0.8) Quote(best, passage.location) else null
    }

    fun check(docName: String, modelStatus: String?, answer: String, claimed: List<Pair<Chunk, String>>): AnswerCard {
        if (modelStatus == null || modelStatus == "not_found" || answer.isBlank())
            return AnswerCard(docName, Status.NOT_FOUND, "", missing = "The document does not seem to answer this.")
        val quotes = claimed.mapNotNull { (c, t) -> locate(c, t) }.distinctBy { it.text }
        val withheld = AnswerCard(docName, Status.NOT_FOUND, "", missing = "An answer was drafted but the document does not back it, so it is not shown.")
        if (quotes.isEmpty()) return withheld

        val evidence = quotes.joinToString(" ") { it.text }
        val evidenceWords = Text.words(evidence).toSet()
        val evidenceTerms = Text.terms(evidence).toSet()
        // Names and numbers must appear in the quotes exactly.
        val names = Regex("\\b[A-Z][a-zA-Z'-]+").findAll(answer).map { it.value.lowercase().removeSuffix("'s") }
            .filter { it !in setOf("the", "a", "an", "he", "she", "it", "they", "his", "her", "yes", "no", "in", "on", "by", "to") }.toSet()
        val numbers = Regex("\\d+(\\.\\d+)?").findAll(answer).map { it.value }.toSet()
        val unbacked = (names.filter { n -> Text.words(n).any { it !in evidenceWords } } + numbers.filter { it !in evidenceWords })
        val terms = Text.terms(answer).toSet()
        val support = if (terms.isEmpty()) 1.0 else terms.count { it in evidenceTerms }.toDouble() / terms.size

        var status = when (modelStatus) { "found" -> Status.FOUND; "inferred" -> Status.INFERRED; else -> Status.PARTLY }
        var missing: String? = null
        when {
            unbacked.isNotEmpty() -> return withheld.copy(missing = "An answer was drafted but these words are not in the document: ${unbacked.joinToString(", ")}. It is not shown.")
            support < 0.4 -> return withheld
            support < 0.7 && status == Status.FOUND -> status = Status.INFERRED
        }
        if (status == Status.PARTLY) missing = "The document answers only part of the question."
        return AnswerCard(docName, status, answer, quotes, missing = missing,
            howWorkedOut = if (status == Status.INFERRED) "Worked out from the quoted text; the document does not say it in these words." else null)
    }
}
