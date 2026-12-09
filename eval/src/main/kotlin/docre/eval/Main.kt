package docre.eval

import docre.app.LlamaLlm
import docre.engine.AnswerCard
import docre.engine.DbFactory
import docre.engine.Library
import docre.engine.Llm
import docre.engine.Status
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Runs the gold questions through the real engine and the real model, and writes results.
 * Usage: eval LIB_FILE MODEL_FILE MODEL_NAME DATA_DIR OUT_DIR [EMBEDDING_MODEL_FILE]
 * DATA_DIR holds inventory_synthetic.xlsx, gold_inventory.jsonl, gold_ramayana.jsonl, ramayana_vol*.txt
 */
fun main(args: Array<String>) {
    val (lib, model, modelName, dataDir, outDir) = args
    val data = File(dataDir); val out = File(outDir).apply { mkdirs() }
    val threads = Runtime.getRuntime().availableProcessors()
    LlamaLlm.load(lib, model, threads)
    val embedder = args.getOrNull(5)?.let { LlamaLlm.embedder(it, threads) }
    val rec = Recorder(LlamaLlm)
    val results = mutableListOf<JsonObject>()

    fun run(set: String, docs: List<File>, gold: File) {
        val work = File(out, "lib-$set").apply { deleteRecursively() }
        val library = Library(work, DbFactory { p, ro -> JdbcDb(p, ro) }, { rec }, PdfBoxDesktop, embedder?.let { e -> { e } })
        for (d in docs) library.ingest(library.add(d), d)
        var previous: Pair<String, String>? = null
        var verbose = 2
        for (line in gold.readLines().filter { it.isNotBlank() }) {
            val g = Json.parseToJsonElement(line).jsonObject
            val q = g["question"]!!.jsonPrimitive.content
            rec.calls.clear(); rec.prompts.clear()
            val t0 = System.currentTimeMillis()
            val cards = try { library.ask(q, previous) } catch (e: Exception) {
                listOf(AnswerCard("ERROR", Status.NOT_FOUND, "", missing = e.toString()))
            }
            val secs = (System.currentTimeMillis() - t0) / 1000.0
            val verdict = when {
                set == "inventory" -> scoreInventory(g, cards)
                g["must"] != null -> scoreText(g, cards)
                else -> "review"
            }
            previous = q to cards.joinToString(" / ") { it.answer }
            val r = JsonObject(mapOf(
                "set" to JsonPrimitive(set), "id" to g["id"]!!, "question" to JsonPrimitive(q),
                "expected" to (g["expected"] ?: g["expected_draft"] ?: JsonNull),
                "expected_status" to g["expected_status"]!!, "verdict" to JsonPrimitive(verdict),
                "seconds" to JsonPrimitive(secs),
                "cards" to JsonArray(cards.map { c -> JsonObject(mapOf(
                    "doc" to JsonPrimitive(c.docName), "status" to JsonPrimitive(c.status.label),
                    "answer" to JsonPrimitive(c.answer), "how" to JsonPrimitive(c.howWorkedOut),
                    "missing" to JsonPrimitive(c.missing),
                    "quotes" to JsonArray(c.quotes.map { JsonPrimitive("${it.text} [${it.location}]") }),
                )) }),
                "model_calls" to JsonArray(rec.calls.map { JsonPrimitive(it) }),
            ))
            results += r
            println("[$modelName] ${g["id"]!!.jsonPrimitive.content} $verdict ${"%.1f".format(secs)}s :: $q -> " +
                cards.joinToString(" || ") { "${it.status.label}: ${it.answer.replace('\n', ' ').take(160)}" })
            rec.calls.forEach { println("    model> ${it.replace('\n', ' ').take(400)}") }
            if (verbose-- > 0) rec.prompts.forEach { println("    prompt> ${it.replace("\n", " | ").take(3000)}") }
        }
    }

    val sets = (System.getenv("EVAL_SETS") ?: "inventory,ramayana,testpdf").split(",")
    if ("inventory" in sets) run("inventory", listOf(File(data, "inventory_synthetic.xlsx")), File(data, "gold_inventory.jsonl"))
    if ("testpdf" in sets) run("testpdf", listOf(File(data, "testpdf_onepiece_cow.pdf")), File(data, "gold_testpdf.jsonl"))
    val ram = data.listFiles { f -> f.name.startsWith("ramayana_vol") }!!.sortedBy { it.name }
    if (ram.isNotEmpty() && "ramayana" in sets) run("ramayana", ram, File(data, "gold_ramayana.jsonl"))

    File(out, "results-$modelName.jsonl").writeText(results.joinToString("\n") { it.toString() } + "\n")
    for ((set, rs) in results.groupBy { it["set"]!!.jsonPrimitive.content }) {
        val counts = rs.groupingBy { it["verdict"]!!.jsonPrimitive.content }.eachCount()
        println("[$modelName] SUMMARY $set: ${rs.size} questions, $counts")
    }
}

/** Keeps the raw model replies so failures can be diagnosed. */
class Recorder(private val inner: Llm) : Llm {
    val calls = mutableListOf<String>()
    val prompts = mutableListOf<String>()
    override fun complete(system: String, user: String, grammar: String?, maxTokens: Int): String {
        prompts += user
        return inner.complete(system, user, grammar, maxTokens).also { calls += it }
    }
}

private fun numbers(s: String) = Regex("-?\\d[\\d,]*(\\.\\d+)?").findAll(s).mapNotNull { it.value.replace(",", "").toDoubleOrNull() }.toList()

/**
 * Text scoring: every "must" item (alternatives split by |) must appear in an answer.
 * Verdicts: pass, partly (right but labelled Partly), missed (said not found), wrong, made-up (answered an unanswerable).
 */
fun scoreText(g: JsonObject, cards: List<AnswerCard>): String {
    val answered = cards.filter { it.status != Status.NOT_FOUND }
    if (g["expected_status"]!!.jsonPrimitive.content == "not_found") return if (answered.isEmpty()) "pass" else "made-up"
    if (answered.isEmpty()) return "missed"
    val must = g["must"]!!.jsonArray.map { it.jsonPrimitive.content }
    val hit = answered.firstOrNull { c -> must.all { m -> m.split("|").any { alt -> Regex("\\b" + Regex.escape(alt), RegexOption.IGNORE_CASE).containsMatchIn(c.answer) } } }
    return when { hit == null -> "wrong"; hit.status == Status.PARTLY -> "partly"; else -> "pass" }
}

/** Exact-answer scoring for the synthetic inventory set. */
fun scoreInventory(g: JsonObject, cards: List<AnswerCard>): String {
    val expStatus = g["expected_status"]!!.jsonPrimitive.content
    val c = cards.first()
    if (expStatus == "not_found") return if (cards.all { it.status == Status.NOT_FOUND }) "pass" else "fail"
    if (c.status == Status.NOT_FOUND) return "fail"
    val text = c.answer
    val nums = numbers(text)
    fun has(x: Double) = nums.any { kotlin.math.abs(it - x) < 0.011 }
    val ok = when (val e: JsonElement = g["expected"]!!) {
        is JsonArray -> if (e.isEmpty()) text.startsWith("None") else e.all { text.contains(it.jsonPrimitive.content, ignoreCase = true) }
        is JsonObject -> listOf("Week 49 revenue", "Week 48 revenue").all { k -> has(e[k]!!.jsonPrimitive.doubleOrNull!!) }
        is JsonPrimitive -> e.doubleOrNull?.let { has(it) } ?: text.contains(e.content, ignoreCase = true)
        else -> false
    }
    return if (ok) "pass" else "fail"
}
