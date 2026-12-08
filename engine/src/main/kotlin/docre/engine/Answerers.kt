package docre.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** GBNF grammars that force the model to reply in the exact JSON shape we parse. */
object Grammars {
    private const val COMMON = """
string ::= "\"" ( [^"\\\x7F\x00-\x1F] | "\\" ( ["\\/bfnrt] | "u" [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] ) )* "\""
ws ::= [ \t\n]?
"""
    const val TEXT_ANSWER = """root ::= "{" ws "\"status\":" ws status "," ws "\"answer\":" ws string "," ws "\"sources\":" ws "[" ws ( num ( "," ws num )* )? ws "]" ws "}"
status ::= "\"found\"" | "\"inferred\"" | "\"partly\"" | "\"not_found\""
num ::= [1-9] [0-9]?""" + COMMON

    const val TABLE_QUERY = """root ::= "{" ws "\"answerable\":" ws ( "true" "," ws "\"sql\":" ws string "," ws "\"assumption\":" ws string | "false" ) ws "}"""" + COMMON
}

private val json = Json { ignoreUnknownKeys = true; isLenient = true }

private fun parseObject(s: String): JsonObject? = runCatching {
    json.parseToJsonElement(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1)).jsonObject
}.getOrNull()

/** Answers from text passages of one document, then checks the answer against those passages. */
class TextAnswerer(private val llm: Llm) {
    companion object {
        val SYSTEM = """
You answer a question using ONLY the numbered passages from one document. Never use outside knowledge.
Reply in JSON with:
- status: "found" if the passages state the answer; "inferred" if it clearly follows from the passages but is not stated in words; "partly" if they answer only part of the question; "not_found" if they do not contain the answer.
- answer: a short, direct answer in plain English. Copy names and numbers exactly as written. Empty if not_found.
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
        return Verifier.check(docName, question, status, answer, sources.ifEmpty { passages })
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

/**
 * Answers numeric and list questions about spreadsheets. The model only writes a read-only SQL query;
 * SQLite does all the arithmetic, so numbers are exact.
 */
class TableAnswerer(private val llm: Llm) {
    companion object {
        val SYSTEM = """
You turn a question about spreadsheet tables into ONE SQLite SELECT query. You never calculate yourself; the query does all maths.
Rules:
- Use only the tables and columns listed. Text comparisons ignore case.
- If a needed quantity has no column (for example revenue or profit), compute it from other columns and say how in "assumption".
- Words like "this week" or "latest" mean the latest value in the data.
- Give columns clear names with AS, for example SUM(units_sold) AS total_units.
- If the tables cannot answer the question (missing information, or dates or items not in the data), reply {"answerable": false}.
- "assumption": a short plain-English note on how you read the question, or "" if none.
""".trim()

        private val FORBIDDEN = Regex("\\b(insert|update|delete|drop|alter|create|attach|detach|pragma|replace|vacuum|reindex|load_extension|transaction|commit|savepoint)\\b", RegexOption.IGNORE_CASE)

        /** Returns the cleaned query, or null if it is not a single read-only SELECT. */
        fun validate(sql: String): String? {
            val s = sql.trim().trimEnd(';').trim()
            if (s.isEmpty() || s.contains(';')) return null
            if (!Regex("^(select|with)\\b", RegexOption.IGNORE_CASE).containsMatchIn(s)) return null
            if (FORBIDDEN.containsMatchIn(s)) return null
            return s
        }
    }

    /** Returns null when the tables path fails, so the caller can fall back to text search. */
    fun answer(docName: String, question: String, db: Db, tables: List<TableInfo>, previous: String? = null): AnswerCard? {
        val schema = Tables.describe(db, tables)
        var user = buildString {
            append(schema).append('\n')
            previous?.let { append("Earlier in this conversation: $it\n") }
            append("Question: $question")
        }
        repeat(2) { attempt ->
            val obj = parseObject(llm.complete(SYSTEM, user, Grammars.TABLE_QUERY, 300)) ?: return null
            if (obj["answerable"]?.jsonPrimitive?.booleanOrNull == false)
                return AnswerCard(docName, Status.NOT_FOUND, "", missing = "The tables in this document do not contain this information.")
            val sql = obj["sql"]?.jsonPrimitive?.contentOrNull?.let(::validate) ?: return null
            val assumption = obj["assumption"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val result = try {
                db.query("SELECT * FROM ($sql) LIMIT 200")
            } catch (e: Exception) {
                if (attempt == 0) user += "\n\nYour previous query failed: $sql\nError: ${e.message?.take(200)}\nWrite a corrected query."
                null
            } ?: return@repeat
            return card(docName, result, sql, assumption)
        }
        return null
    }

    private fun card(docName: String, r: QueryResult, sql: String, assumption: String): AnswerCard {
        val how = buildString {
            if (assumption.isNotEmpty()) append("Assumption: $assumption\n")
            append("Calculated on your phone from the table data with this query:\n$sql")
        }
        val allNull = r.rows.isNotEmpty() && r.rows.all { row -> row.all { it == null } }
        if (allNull) return AnswerCard(docName, Status.NOT_FOUND, "", howWorkedOut = how, missing = "No rows in the data match the question.")
        val answer = when {
            r.rows.isEmpty() -> "None. No rows in the data match."
            r.rows.size == 1 && r.columns.size == 1 -> "${label(r.columns[0])}: ${Tables.fmt(r.rows[0][0])}"
            r.columns.size == 1 -> r.rows.joinToString(", ") { Tables.fmt(it[0]) }
            r.rows.size == 1 -> r.columns.indices.joinToString("\n") { "${label(r.columns[it])}: ${Tables.fmt(r.rows[0][it])}" }
            else -> r.columns.joinToString(" | ") { label(it) } + "\n" +
                r.rows.take(20).joinToString("\n") { row -> row.joinToString(" | ") { Tables.fmt(it) } } +
                if (r.rows.size > 20) "\n… and ${r.rows.size - 20} more rows" else ""
        }
        return AnswerCard(docName, Status.FOUND, answer, howWorkedOut = how)
    }

    private fun label(col: String): String = col.replace('_', ' ').trim().replaceFirstChar { it.uppercase() }
}
