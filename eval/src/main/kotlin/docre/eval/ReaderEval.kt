package docre.eval

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import docre.app.LlamaLlm
import docre.engine.AnswerCard
import docre.engine.DbFactory
import docre.engine.ExtractiveReader
import docre.engine.Library
import docre.engine.Llm
import docre.engine.QaNet
import docre.engine.SpanAnswerer
import docre.engine.Status
import docre.engine.WordPiece
import docre.engine.ByteBpe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.LongBuffer

/** Runs the answer-finder model through ONNX Runtime on a desktop CPU. */
class OnnxQaNet(modelFile: String) : QaNet {
    private val env = OrtEnvironment.getEnvironment()
    private val session = env.createSession(modelFile, OrtSession.SessionOptions())
    private val wantsTypes = "token_type_ids" in session.inputNames
    override fun run(inputIds: LongArray, attentionMask: LongArray, passageStart: Int): Pair<FloatArray, FloatArray> {
        val shape = longArrayOf(1, inputIds.size.toLong())
        val types = LongArray(inputIds.size) { if (it >= passageStart) 1L else 0L }
        OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), shape).use { ids ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(attentionMask), shape).use { mask ->
              OnnxTensor.createTensor(env, LongBuffer.wrap(types), shape).use { tt ->
                val inputs = if (wantsTypes) mapOf("input_ids" to ids, "attention_mask" to mask, "token_type_ids" to tt)
                    else mapOf("input_ids" to ids, "attention_mask" to mask)
                session.run(inputs).use { r ->
                    @Suppress("UNCHECKED_CAST")
                    val s = (r.get("start_logits").get().value as Array<FloatArray>)[0]
                    @Suppress("UNCHECKED_CAST")
                    val e = (r.get("end_logits").get().value as Array<FloatArray>)[0]
                    return s to e
                }
              }
            }
        }
    }
}

/**
 * Gold questions through search + the answer-finder (no language model).
 * Usage: reader-eval ONNX_FILE VOCAB_FILE DATA_DIR OUT_DIR [LLAMA_LIB EMBEDDING_MODEL]
 * MIN_SCORE (env) sets the "Not Provided in Docs" line; default 0.3. EVAL_SETS picks sets (default testpdf).
 */
fun main(args: Array<String>) {
    val merges = System.getenv("MERGES")
    val tokenizer = if (merges != null) ByteBpe(File(args[1]).readText(), File(merges).readLines())
        else WordPiece(File(args[1]).readLines(), lowercase = System.getenv("UNCASED") == "1")
    val reader = ExtractiveReader(tokenizer, OnnxQaNet(args[0]))
    val minScore = System.getenv("MIN_SCORE")?.toDouble() ?: 0.3
    val nullRatio = System.getenv("NULL_RATIO")?.toDouble() ?: 0.0
    val data = File(args[2]); val out = File(args[3]).apply { mkdirs() }
    val embedder = if (args.size >= 6) {
        LlamaLlm.embedder(args[5], Runtime.getRuntime().availableProcessors())
    } else null
    val noLlm = object : Llm { override fun complete(system: String, user: String, grammar: String?, maxTokens: Int) = error("no language model in this test") }
    val results = mutableListOf<JsonObject>()
    fun run(set: String, docs: List<File>, gold: File) {
        val work = File(out, "lib-$set").apply { deleteRecursively() }
        val library = Library(work, DbFactory { p, ro -> JdbcDb(p, ro) }, { noLlm }, PdfBoxDesktop,
            embedder?.let { e -> { e } }, { SpanAnswerer(reader, minScore, nullRatio, System.getenv("COVER")?.toDouble() ?: 0.0) })
        for (d in docs) library.ingest(library.add(d), d)
        for (line in gold.readLines().filter { it.isNotBlank() }) {
            val g = Json.parseToJsonElement(line).jsonObject
            val q = g["question"]!!.jsonPrimitive.content
            val t0 = System.nanoTime()
            val cards = try { library.ask(q) } catch (e: Exception) {
                listOf(AnswerCard("ERROR", Status.NOT_FOUND, "", missing = e.toString()))
            }
            val ms = (System.nanoTime() - t0) / 1_000_000
            val verdict = if (g["must"] != null) scoreText(g, cards) else "review"
            val c = cards.first()
            results += JsonObject(mapOf("set" to JsonPrimitive(set), "id" to g["id"]!!, "question" to JsonPrimitive(q),
                "verdict" to JsonPrimitive(verdict), "ms" to JsonPrimitive(ms), "answer" to JsonPrimitive(c.answer),
                "detail" to JsonPrimitive(c.howWorkedOut ?: c.missing ?: ""),
                "quotes" to JsonArray(c.quotes.map { JsonPrimitive("${it.text} [${it.location}]") })))
            println("${g["id"]!!.jsonPrimitive.content} $verdict ${ms}ms :: $q -> ${if (c.status == Status.NOT_FOUND) SpanAnswerer.NOT_PROVIDED else c.answer} (${c.howWorkedOut ?: ""}) | ${c.quotes.firstOrNull()?.text?.take(160) ?: ""}")
        }
    }
    val sets = (System.getenv("EVAL_SETS") ?: "testpdf").split(",")
    if ("testpdf" in sets) run("testpdf", listOf(File(data, "testpdf_onepiece_cow.pdf")), File(data, "gold_testpdf.jsonl"))
    if ("holdout" in sets) run("holdout", listOf(File(data, "testpdf_onepiece_cow.pdf")), File(data, "gold_testpdf_holdout.jsonl"))
    val ram = data.listFiles { f -> f.name.startsWith("ramayana_vol") }!!.sortedBy { it.name }
    if (ram.isNotEmpty() && "ramayana" in sets) run("ramayana", ram, File(data, "gold_ramayana.jsonl"))
    File(out, "results-reader.jsonl").writeText(results.joinToString("\n") + "\n")
    for ((set, rs) in results.groupBy { it["set"]!!.jsonPrimitive.content })
        println("SUMMARY $set (min score $minScore, null ratio $nullRatio): ${rs.size} questions, ${rs.groupingBy { it["verdict"]!!.jsonPrimitive.content }.eachCount()}")
}
