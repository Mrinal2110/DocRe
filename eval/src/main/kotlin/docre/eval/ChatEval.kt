package docre.eval

import docre.engine.ChatAnswerer
import docre.engine.ChatReply
import docre.engine.DbFactory
import docre.engine.ExtractiveReader
import docre.engine.Library
import docre.engine.Match
import docre.engine.ReplyKind
import docre.engine.WordPiece
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.concurrent.thread

/**
 * Scores the chat answer layer part by part on the gold questions (keywords search, as in the app):
 *  4 search     the passage holding the answer is among those handed to chat
 *  5 finder     some pick (before checks) lands in a sentence holding the answer
 *  6 checker    "Direct match" labels that are right / wrong; not-in-document questions with nothing shown
 *  7 presenter  every shown passage is word for word from the document, <= 3, with document and page
 *  8 chat       the full reply: answer in passage #1 / in any shown, Not Provided, still reading, books to cloud
 * Usage: chat-eval ONNX_FILE VOCAB_FILE DATA_DIR OUT_DIR   (bert-base-uncased-squad2: UNCASED=1)
 */
fun main(args: Array<String>) {
    val reader = ExtractiveReader(WordPiece(File(args[1]).readLines(), lowercase = System.getenv("UNCASED") == "1"), OnnxQaNet(args[0]))
    val chat = ChatAnswerer(reader)
    val data = File(args[2]); val out = File(args[3]).apply { mkdirs() }
    fun lib(name: String) = Library(File(out, name).apply { deleteRecursively() }, DbFactory { p, ro -> JdbcDb(p, ro) }, PdfBoxDesktop)
    fun gold(f: String) = File(data, f).readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
    fun must(g: JsonObject) = g["must"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
    fun holds(text: String, m: List<String>) = m.isNotEmpty() && m.all { alt -> alt.split("|").any { Regex("\\b" + Regex.escape(it), RegexOption.IGNORE_CASE).containsMatchIn(text) } }
    fun inDoc(g: JsonObject) = g["expected_status"]!!.jsonPrimitive.content != "not_found"
    val pdf = File(data, "testpdf_onepiece_cow.pdf")
    val ram = listOf(File(data, "ramayana_vol1.txt"), File(data, "ramayana_vol2.txt"))
    val log = StringBuilder()
    fun say(s: String) { println(s); log.appendLine(s) }

    fun show(r: ChatReply) = when (r.kind) {
        ReplyKind.FOUND -> r.passages.joinToString(" || ") { "[${it.match.label} ${it.ref.label()}] ${it.text.take(90)}" }
        else -> r.text + r.pointers.joinToString("") { " | look at ${it.ref.label()}: ${it.paragraph.take(60)}" }
    }

    // ---------- Short document (phone answers it) ----------
    fun shortDoc(label: String, qs: List<JsonObject>) {
        val l = lib("chat-testpdf"); l.ingest(l.add(pdf), pdf)
        val chunks = JdbcDb(File(out, "chat-testpdf/library.db").path, true).let { db ->
            db.query("SELECT text FROM chunks").rows.map { it[0] as String }.also { db.close() } }
        val ans = qs.filter { inDoc(it) && must(it).isNotEmpty() }; val not = qs.filter { !inDoc(it) }
        var searchOk = 0; var finderOk = 0; var top1 = 0; var any = 0; var directRight = 0; var directWrong = 0
        var shownTotal = 0; var shownOff = 0; var verbatim = 0; var located = 0; var maxThree = true
        var pointered = 0; var pointerNotInDoc = 0; var pointerRight = 0
        var notInDocClean = 0; var notInDocDirect = 0; var relatedOnly = 0
        val perQ = mutableListOf<String>()
        for (g in qs) {
            val q = g["question"]!!.jsonPrimitive.content; val m = must(g); val id = g["id"]!!.jsonPrimitive.content
            val r = l.chat(q, null, chat)
            if (r.passages.size > 3) maxThree = false
            for (p in r.passages) { shownTotal++; if (chunks.any { p.text in it }) verbatim++; if (p.docName.isNotBlank() && p.ref.page != null && p.paragraph.contains(p.text)) located++ }
            if (r.pointers.isNotEmpty()) { pointered++; if (!inDoc(g)) pointerNotInDoc++ else if (r.pointers.any { holds(it.paragraph, m) }) pointerRight++ }
            if (!inDoc(g)) {
                if (r.kind == ReplyKind.NOT_PROVIDED) notInDocClean++
                if (r.passages.any { it.match == Match.DIRECT }) notInDocDirect++
                perQ += "$id (not in doc): ${r.kind} ${show(r).take(160)}"
                continue
            }
            // Part 4 and 5 need the candidates, so run the finder on the same passages search gave chat.
            val passages = l.searchPassages(q, 60).take(8)
            if (passages.any { holds(it.text, m) }) searchOk++
            val cands = passages.mapNotNull { chat.judge(q, "doc", it) }
            if (cands.any { holds(it.sentence, m) }) finderOk++
            val ok = r.passages.map { holds(it.text, m) }
            if (ok.firstOrNull() == true) top1++
            if (ok.any { it }) any++
            shownOff += ok.count { !it }
            r.passages.forEachIndexed { k, p -> if (p.match == Match.DIRECT) { if (ok[k]) directRight++ else directWrong++ } }
            if (r.passages.isNotEmpty() && r.passages.none { it.match == Match.DIRECT }) relatedOnly++
            perQ += "$id: ${if (ok.firstOrNull() == true) "RIGHT#1" else if (ok.any { it }) "RIGHT#2-3" else if (r.kind == ReplyKind.NOT_PROVIDED) "NOT-PROVIDED" else "OFF"} :: $q -> ${show(r).take(200)}"
        }
        val n = ans.size
        say("=== Short document, $label: test PDF, ${n} answerable + ${not.size} not-in-document questions ===")
        perQ.forEach(::say)
        say("PART 4 search:    answer passage among the 8 handed to chat: $searchOk/$n")
        say("PART 5 finder:    some pick sits in a sentence holding the answer: $finderOk/$n")
        say("PART 6 checker:   'Direct match' labels right $directRight, wrong $directWrong; not-in-doc questions answered 'Not Provided in Docs': $notInDocClean/${not.size} (any labelled Direct: $notInDocDirect)")
        say("PART 7 presenter: $shownTotal passages shown, word for word $verbatim/$shownTotal, with document+page+paragraph $located/$shownTotal, never more than 3: $maxThree")
        say("GUIDANCE:         'Not Provided' replies with a look-here pointer: $pointered (pointer holds the answer: $pointerRight; on not-in-doc questions: $pointerNotInDoc)")
        say("PART 8 chat:      answer in passage #1 $top1/$n, in any shown $any/$n; shown passages without the answer $shownOff; replies with only Related matches $relatedOnly")
        l.close()
    }
    shortDoc("questions used while tuning", gold("gold_testpdf.jsonl") + gold("gold_testpdf_holdout.jsonl"))
    shortDoc("fresh questions written after tuning", gold("gold_testpdf_fresh.jsonl"))

    // ---------- Book: must go to the cloud, never answered by the phone ----------
    run {
        val l = lib("chat-ramayana"); ram.forEach { l.ingest(l.add(it), it) }
        val qs = gold("gold_ramayana.jsonl")
        val kinds = qs.map { l.chat(it["question"]!!.jsonPrimitive.content, null, chat).kind }
        say("\n=== Book: Ramayana (2 volumes), ${qs.size} questions ===")
        say("PART 8 chat:      handed to the cloud ${kinds.count { it == ReplyKind.NEEDS_CLOUD }}/${qs.size}; passages shown by the phone ${kinds.count { it == ReplyKind.FOUND }}; other ${kinds.groupingBy { it }.eachCount()}")
        l.close()
    }

    // ---------- Chat behaviour: still reading, small talk, follow-ups, empty library ----------
    run {
        val l = lib("chat-behaviour")
        val empty = l.chat("Who created One Piece?", null, chat)
        l.ingest(l.add(pdf), pdf)
        // A newly added document counts as "being read" until its ingest finishes.
        val id = l.add(ram[0])
        val during = l.chat("Who is Rama's father?", null, chat)
        val duringPdf = l.chat("Who created One Piece?", null, chat)
        thread { l.ingest(id, ram[0]) }.join()
        val after = l.chat("Who is Rama's father?", null, chat)
        val hi = l.chat("hi", null, chat); val thanks = l.chat("thank you", null, chat); val help = l.chat("what can you do?", null, chat)
        val first = l.chat("Who is Zoro?", null, chat)
        val follow = l.chat("What is his dream?", "Who is Zoro?", chat)
        say("\n=== Chat behaviour ===")
        say("empty library        -> ${empty.kind}: ${empty.text}")
        say("book being read      -> ${during.kind}: ${show(during)}")
        say("PDF while book reads -> ${duringPdf.kind}: ${show(duringPdf).take(160)} | still reading noted: ${duringPdf.stillReading}")
        say("book after reading   -> ${after.kind}: ${show(after)}")
        say("'hi'                 -> ${hi.kind}: ${hi.text}")
        say("'thank you'          -> ${thanks.kind}: ${thanks.text}")
        say("'what can you do?'   -> ${help.kind}")
        say("'Who is Zoro?'       -> ${first.kind}: ${show(first).take(200)}")
        say("follow-up 'What is his dream?' -> ${follow.kind}: ${show(follow).take(200)}")
        l.close()
    }
    File(out, "chat-eval.log").writeText(log.toString())
}
