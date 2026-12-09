package docre.app

import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import docre.engine.ChatAnswerer
import docre.engine.ChatReply
import docre.engine.ExtractiveReader
import docre.engine.Library
import docre.engine.Match
import docre.engine.ReplyKind
import docre.engine.ShownPassage
import docre.engine.SmallTalk
import docre.engine.WordPiece
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * One screen: download the answer-finder once, add documents, then chat. Every answer in the chat is the
 * document's own words (up to 3 passages, each with document, page and "Direct match"/"Related match"),
 * or exactly "Not Provided in Docs". Plain Android views keep the app small and easy to change.
 */
class MainActivity : AppCompatActivity() {
    companion object {
        /** Documents longer than this many passages (about 30 pages) are answered from the cloud reading, not the phone. */
        const val BOOK_PASSAGES = 120
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ingestLock = Mutex()
    private lateinit var library: Library
    private val prefs by lazy { getSharedPreferences("docre", MODE_PRIVATE) }
    private val progressText = mutableMapOf<Long, String>()
    private var lastQuestion: String? = null
    private var chat: ChatAnswerer? = null

    private lateinit var modelStatus: TextView
    private lateinit var modelBar: ProgressBar
    private lateinit var modelButton: Button
    private lateinit var docList: LinearLayout
    private lateinit var docHeader: TextView
    private lateinit var question: EditText
    private lateinit var askButton: Button
    private lateinit var readingBanner: TextView
    private lateinit var messages: LinearLayout
    private lateinit var scroll: ScrollView

    private val pickDoc = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keyword search only: on short documents it found the answer passage for 36 of 36 test questions,
        // and mixing in meaning search made the ranking worse (component test, 9 Dec).
        library = Library(File(filesDir, "library"), AndroidDb.factory, { LlamaLlm }, PdfBoxReader(this), null, null, BOOK_PASSAGES)
        setContentView(buildUi())
        refreshModel(); refreshDocs()
        resumeDownloadWatch()
        bot(SmallTalk.HELLO)
        // Finish any document whose ingest was interrupted (app closed mid-way).
        library.unfinished().forEach { (id, f) -> ingest(id, f) }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    // ---------------- UI ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: CharSequence, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4)); setTextIsSelectable(true)
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply { text = s; isAllCaps = false; setOnClickListener { onClick() } }

    private fun rounded(color: Int, radius: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(24), dp(16), dp(16)) }
        col.addView(text("DocRe", 26f, true))
        col.addView(text("Answers from your own documents, in their own words. Short documents are answered on this phone.", 14f))

        col.addView(text("1. Answer-finder", 19f, true).apply { setPadding(0, dp(16), 0, dp(4)) })
        modelStatus = text("", 14f); col.addView(modelStatus)
        modelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        col.addView(modelBar)
        modelButton = button("Download (110 MB)") { startDownload() }
        col.addView(modelButton)

        docHeader = text("2. Documents", 19f, true).apply { setPadding(0, dp(16), 0, dp(4)) }
        col.addView(docHeader)
        col.addView(text("Word (.docx), text and text-based PDF. English only for now. Up to about 30 pages are answered on the phone.", 13f))
        col.addView(button("Add document") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }, pickDoc)
        })
        docList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(docList)

        col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(16), 0, dp(4))
            addView(text("3. Chat", 19f, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(button("New topic") { lastQuestion = null; messages.removeAllViews(); bot(SmallTalk.HELLO) })
            addView(button("Share log") { shareLog() })
        })
        messages = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(messages)
        scroll = ScrollView(this).apply { addView(col, MATCH_PARENT, WRAP_CONTENT) }

        readingBanner = text("", 13f).apply {
            visibility = View.GONE; setPadding(dp(16), dp(6), dp(16), dp(6)); setBackgroundColor(Color.rgb(255, 243, 205))
        }
        question = EditText(this).apply {
            hint = "Ask about your documents"; imeOptions = EditorInfo.IME_ACTION_SEND; isSingleLine = false; maxLines = 4
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { ask(); true } else false }
        }
        askButton = button("Send") { ask() }
        val inputRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(8))
            addView(question, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)); addView(askButton)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(readingBanner, MATCH_PARENT, WRAP_CONTENT)
            addView(inputRow, MATCH_PARENT, WRAP_CONTENT)
        }
    }

    // ---------------- Answer-finder model ----------------

    private fun readerReady() = Models.isReady(this, Models.reader) && Models.isReady(this, Models.readerVocab)

    private fun refreshModel() {
        modelButton.visibility = if (readerReady()) View.GONE else View.VISIBLE
        modelStatus.text = when {
            readerReady() -> "Ready on this phone. Works offline."
            prefs.getLong("download_reader", -1) >= 0 -> "Downloading…"
            else -> "Not downloaded yet. Download once over Wi-Fi; it then works offline."
        }
    }

    private fun startDownload() {
        if (readerReady()) { refreshModel(); return }
        if (!Models.isReady(this, Models.readerVocab)) Models.download(this, Models.readerVocab)
        prefs.edit().putLong("download_reader", Models.download(this, Models.reader)).apply()
        resumeDownloadWatch()
    }

    private fun resumeDownloadWatch() {
        val id = prefs.getLong("download_reader", -1)
        if (id < 0) return
        scope.launch {
            modelBar.visibility = View.VISIBLE
            while (true) {
                val (pct, status) = Models.progress(this@MainActivity, id) ?: (0 to DownloadManager.STATUS_FAILED)
                modelBar.progress = pct
                modelStatus.text = "Downloading… $pct%"
                if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) {
                    prefs.edit().remove("download_reader").apply()
                    modelBar.visibility = View.GONE
                    delay(1500) // the small word list may still be finishing
                    if (!readerReady()) modelStatus.text = "Download failed. Check the connection and try again."
                    else refreshModel()
                    break
                }
                delay(1000)
            }
        }
    }

    private fun answerer(): ChatAnswerer = chat ?: ChatAnswerer(ExtractiveReader(
        WordPiece(Models.file(this, Models.readerVocab).readLines(), lowercase = true),
        OnnxQaNet(Models.file(this, Models.reader).path))).also { chat = it }

    // ---------------- Documents ----------------

    private fun refreshDocs() {
        val docs = library.documents()
        docHeader.text = "2. Documents (${docs.size} of ${Library.MAX_DOCS})"
        val reading = docs.filter { it.status == Library.INGESTING }
        readingBanner.visibility = if (reading.isEmpty()) View.GONE else View.VISIBLE
        readingBanner.text = "Still reading ${reading.joinToString(", ") { "“${it.name}” ${progressText[it.id] ?: ""}".trim() }}. You can ask about your other documents meanwhile."
        docList.removeAllViews()
        for (d in docs) {
            val status = when (d.status) {
                Library.READY -> "Ready"
                Library.INGESTING -> "Preparing… ${progressText[d.id] ?: ""}"
                else -> "Could not read: ${d.error}"
            }
            docList.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(text("${d.name}\n$status", 14f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(button("Remove") {
                    scope.launch { withContext(Dispatchers.IO) { ingestLock.withLock { library.remove(d.id) } }; refreshDocs() }
                })
            })
        }
    }

    private fun addDocument(uri: Uri) {
        scope.launch {
            try {
                val (id, file) = withContext(Dispatchers.IO) {
                    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: "document"
                    val dir = File(filesDir, "library/files").apply { mkdirs() }
                    val f = File(dir, "${System.currentTimeMillis()}_${name.replace(Regex("[^A-Za-z0-9._ -]"), "_")}")
                    contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
                    try { library.add(f, name) to f } catch (e: Exception) { f.delete(); throw e }
                }
                refreshDocs()
                ingest(id, file)
            } catch (e: Exception) {
                bot(e.message ?: "Could not add that file.")
            }
        }
    }

    private fun ingest(id: Long, file: File) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    ingestLock.withLock {
                        library.ingest(id, file) { step -> scope.launch { progressText[id] = step; refreshDocs() } }
                    }
                }
            } catch (_: Exception) { /* status and error are stored on the document */ }
            progressText.remove(id); refreshDocs()
        }
    }

    // ---------------- Chat ----------------

    private fun ask() {
        val q = question.text.toString().trim()
        if (q.isEmpty()) return
        user(q)
        question.setText("")
        if (!readerReady()) { bot("Download the answer-finder first (step 1). It is needed once; after that chat works offline."); return }
        askButton.isEnabled = false
        val thinking = text("Looking through your documents…", 13f).apply { setTextColor(Color.GRAY) }
        messages.addView(thinking); scrollDown()
        scope.launch {
            val started = System.currentTimeMillis()
            try {
                val reply = withContext(Dispatchers.Default) { library.chat(q, lastQuestion, answerer()) }
                val secs = (System.currentTimeMillis() - started) / 1000.0
                messages.removeView(thinking)
                showReply(reply)
                if (reply.kind != ReplyKind.SMALL_TALK) lastQuestion = q
                log(q, secs, reply)
            } catch (e: Exception) {
                messages.removeView(thinking)
                bot("Something went wrong: ${e.message}")
            } finally {
                askButton.isEnabled = true
            }
        }
    }

    private fun bubble(content: View, mine: Boolean): View = LinearLayout(this).apply {
        gravity = if (mine) Gravity.END else Gravity.START
        setPadding(0, dp(6), 0, dp(6))
        content.background = rounded(if (mine) Color.rgb(220, 235, 255) else Color.rgb(242, 242, 242))
        content.setPadding(dp(12), dp(10), dp(12), dp(10))
        addView(content, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { if (mine) marginStart = dp(48) else marginEnd = dp(24) })
    }

    private fun user(q: String) { messages.addView(bubble(text(q, 15f), mine = true)); scrollDown() }

    private fun bot(s: String) { messages.addView(bubble(text(s, 15f), mine = false)); scrollDown() }

    private fun showReply(r: ChatReply) {
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(text(r.text, 15f, bold = r.kind == ReplyKind.NOT_PROVIDED))
        for (p in r.passages) body.addView(passageView(p))
        if (r.kind == ReplyKind.FOUND && r.stillReading.isNotEmpty())
            body.addView(text("Still reading ${r.stillReading.joinToString(", ") { "“$it”" }}; it may have more once it's ready.", 12f).apply { setTextColor(Color.GRAY) })
        if (r.kind == ReplyKind.FOUND && r.cloudDocs.isNotEmpty())
            body.addView(text(answererLine(r.cloudDocs), 12f).apply { setTextColor(Color.GRAY) })
        messages.addView(bubble(body, mine = false)); scrollDown()
    }

    private fun answererLine(books: List<String>) = chat?.cloudLine(books) ?: ""

    private fun passageView(p: ShownPassage): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 10); setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val direct = p.match == Match.DIRECT
        box.addView(text(p.match.label, 12f, bold = true).apply {
            setTextColor(if (direct) Color.rgb(27, 120, 55) else Color.rgb(150, 100, 0))
        })
        val quoted = SpannableString("“${p.text}”")
        if (p.highlightStart >= 0 && p.highlightEnd <= p.text.length) {
            quoted.setSpan(StyleSpan(Typeface.BOLD), p.highlightStart + 1, p.highlightEnd + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            quoted.setSpan(BackgroundColorSpan(Color.rgb(255, 241, 160)), p.highlightStart + 1, p.highlightEnd + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        box.addView(text(quoted, 15f))
        box.addView(text("${p.docName} · ${p.location}", 12f).apply { setTextColor(Color.GRAY) })
        return LinearLayout(this).apply { setPadding(0, dp(6), 0, 0); addView(box, MATCH_PARENT, WRAP_CONTENT) }
    }

    private fun scrollDown() = scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

    // ---------------- Log (for measuring accuracy) ----------------

    private val logFile get() = File(filesDir, "qa_log.jsonl")

    private fun log(q: String, secs: Double, r: ChatReply) {
        val entry = JsonObject(mapOf(
            "time" to JsonPrimitive(System.currentTimeMillis()),
            "question" to JsonPrimitive(q),
            "seconds" to JsonPrimitive(secs),
            "kind" to JsonPrimitive(r.kind.name),
            "text" to JsonPrimitive(r.text),
            "would_ask_cloud" to JsonPrimitive(r.wouldAskCloud),
            "passages" to JsonArray(r.passages.map { p ->
                JsonObject(mapOf("doc" to JsonPrimitive(p.docName), "where" to JsonPrimitive(p.location),
                    "match" to JsonPrimitive(p.match.label), "text" to JsonPrimitive(p.text),
                    "score" to JsonPrimitive(p.score)))
            }),
            "parts" to JsonArray(r.parts.map { JsonPrimitive("${it.part}: ${if (it.passed) "pass" else "fail"} (${it.detail})") }),
        ))
        logFile.appendText(entry.toString() + "\n")
    }

    private fun shareLog() {
        if (!logFile.exists()) { bot("No questions asked yet."); return }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, logFile.readText().takeLast(200_000))
        }, "Share DocRe chat log"))
    }

    @Deprecated("Simple file picking without the activity-result library")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK || data == null) return
        when (requestCode) {
            pickDoc -> {
                val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
                uris.forEach { addDocument(it) }
            }
        }
    }
}
