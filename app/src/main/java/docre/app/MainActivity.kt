package docre.app

import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.card.MaterialCardView
import docre.engine.AnswerCard
import docre.engine.Library
import docre.engine.Status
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
 * One screen, three steps: pick and download a model, add documents, ask questions.
 * Plain Android views keep the app small and easy to change.
 */
class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ingestLock = Mutex()
    private lateinit var library: Library
    private val prefs by lazy { getSharedPreferences("docre", MODE_PRIVATE) }
    private val progressText = mutableMapOf<Long, String>()
    private var lastTurn: Pair<String, String>? = null

    private lateinit var modelGroup: RadioGroup
    private lateinit var modelStatus: TextView
    private lateinit var modelBar: ProgressBar
    private lateinit var docList: LinearLayout
    private lateinit var docHeader: TextView
    private lateinit var question: EditText
    private lateinit var askButton: Button
    private lateinit var askStatus: TextView
    private lateinit var cards: LinearLayout

    private val pickDoc = 1
    private val pickModel = 2

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        library = Library(File(filesDir, "library"), AndroidDb.factory, { LlamaLlm }, PdfBoxReader(this), {
            LlamaLlm.embedder(applicationInfo.nativeLibraryDir, Models.file(this, Models.search).path)
        })
        setContentView(buildUi())
        refreshModel(); refreshDocs()
        resumeDownloadWatch()
        // Finish any document whose ingest was interrupted (app closed mid-way).
        library.unfinished().forEach { (id, f) -> ingest(id, f) }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    // ---------------- UI ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4)); setTextIsSelectable(true)
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply { text = s; isAllCaps = false; setOnClickListener { onClick() } }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(24), dp(16), dp(48)) }
        col.addView(text("DocRe", 26f, true))
        col.addView(text("Answers from your own documents. Everything runs on this phone; documents never leave it.", 14f))

        col.addView(text("1. Language model", 19f, true).apply { setPadding(0, dp(20), 0, dp(4)) })
        modelGroup = RadioGroup(this)
        Models.choices.forEachIndexed { i, m ->
            modelGroup.addView(RadioButton(this).apply { id = i + 1; text = "${m.title}\n${m.note}" })
        }
        modelGroup.check((Models.choices.indexOfFirst { it.id == prefs.getString("model", Models.choices[0].id) }.coerceAtLeast(0)) + 1)
        modelGroup.setOnCheckedChangeListener { _, id ->
            prefs.edit().putString("model", Models.choices[id - 1].id).apply(); refreshModel()
        }
        col.addView(modelGroup)
        modelStatus = text("", 14f); col.addView(modelStatus)
        modelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        col.addView(modelBar)
        col.addView(LinearLayout(this).apply {
            addView(button("Download model") { startDownload() })
            addView(button("Use a file on this phone") {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, pickModel)
            })
        })

        docHeader = text("2. Documents", 19f, true).apply { setPadding(0, dp(20), 0, dp(4)) }
        col.addView(docHeader)
        col.addView(text("Word (.docx), Excel (.xlsx), CSV, text and text-based PDF. English only for now.", 13f))
        col.addView(button("Add document") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }, pickDoc)
        })
        docList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(docList)

        col.addView(text("3. Ask", 19f, true).apply { setPadding(0, dp(20), 0, dp(4)) })
        question = EditText(this).apply {
            hint = "Ask about your documents"; imeOptions = EditorInfo.IME_ACTION_SEND; isSingleLine = false; maxLines = 4
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { ask(); true } else false }
        }
        col.addView(question)
        askButton = button("Ask") { ask() }
        col.addView(LinearLayout(this).apply {
            addView(askButton)
            addView(button("New topic") { lastTurn = null; cards.removeAllViews(); askStatus.text = "" })
            addView(button("Share log") { shareLog() })
        })
        askStatus = text("", 13f); col.addView(askStatus)
        cards = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(cards)
        return ScrollView(this).apply { addView(col, MATCH_PARENT, WRAP_CONTENT) }
    }

    // ---------------- Model ----------------

    private fun selectedModel() = Models.choices[(modelGroup.checkedRadioButtonId - 1).coerceIn(0, Models.choices.lastIndex)]

    private fun refreshModel() {
        val m = selectedModel()
        modelStatus.text = when {
            Models.isReady(this, m) -> "Ready on this phone."
            prefs.getLong("download_${m.id}", -1) >= 0 -> "Downloading…"
            else -> "Not downloaded yet. Download once over Wi-Fi; it then works offline."
        }
    }

    private fun startDownload() {
        val m = selectedModel()
        if (Models.isReady(this, m)) { modelStatus.text = "Already downloaded."; return }
        prefs.edit().putLong("download_${m.id}", Models.download(this, m)).apply()
        if (!Models.isReady(this, Models.search)) Models.download(this, Models.search)
        resumeDownloadWatch()
    }

    private fun resumeDownloadWatch() {
        val m = selectedModel()
        val id = prefs.getLong("download_${m.id}", -1)
        if (id < 0) return
        scope.launch {
            modelBar.visibility = View.VISIBLE
            while (true) {
                val (pct, status) = Models.progress(this@MainActivity, id) ?: (0 to DownloadManager.STATUS_FAILED)
                modelBar.progress = pct
                modelStatus.text = "Downloading… $pct%"
                if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) {
                    prefs.edit().remove("download_${m.id}").apply()
                    modelBar.visibility = View.GONE
                    if (status == DownloadManager.STATUS_FAILED || !Models.isReady(this@MainActivity, m))
                        modelStatus.text = "Download failed. Check the connection and try again."
                    else refreshModel()
                    break
                }
                delay(1000)
            }
        }
    }

    private fun importModel(uri: Uri) {
        val m = selectedModel()
        modelStatus.text = "Copying model file…"
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)!!.use { i -> Models.file(this@MainActivity, m).outputStream().use { i.copyTo(it) } }
                Models.isReady(this@MainActivity, m)
            }
            modelStatus.text = if (ok) "Ready on this phone." else "That file is not ${m.fileName}. Pick the exact file for the selected model."
        }
    }

    // ---------------- Documents ----------------

    private fun refreshDocs() {
        val docs = library.documents()
        docHeader.text = "2. Documents (${docs.size} of ${Library.MAX_DOCS})"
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
                askStatus.text = e.message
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

    // ---------------- Ask ----------------

    private fun ask() {
        val q = question.text.toString().trim()
        if (q.isEmpty()) return
        val m = selectedModel()
        if (!Models.isReady(this, m)) { askStatus.text = "Download the language model first (step 1)."; return }
        askButton.isEnabled = false
        askStatus.text = "Reading your documents… this can take up to a minute on slower phones."
        scope.launch {
            val started = System.currentTimeMillis()
            try {
                val result = withContext(Dispatchers.Default) {
                    LlamaLlm.load(applicationInfo.nativeLibraryDir, Models.file(this@MainActivity, m).path)
                    library.ask(q, lastTurn)
                }
                val secs = (System.currentTimeMillis() - started) / 1000.0
                askStatus.text = "Answered in %.1f s with %s.".format(secs, m.title.substringBefore(" ("))
                cards.addView(questionView(q), 0)
                result.reversed().forEach { cards.addView(cardView(it), 1) }
                lastTurn = q to result.joinToString(" / ") { it.answer }
                log(q, m.id, secs, result)
                question.setText("")
            } catch (e: Exception) {
                askStatus.text = "Something went wrong: ${e.message}"
            } finally {
                askButton.isEnabled = true
            }
        }
    }

    private fun questionView(q: String) = text("Q: $q", 16f, true).apply { setPadding(0, dp(16), 0, dp(4)) }

    private fun cardView(c: AnswerCard): View {
        val color = when (c.status) {
            Status.FOUND -> Color.rgb(27, 120, 55)
            Status.INFERRED -> Color.rgb(30, 90, 170)
            Status.PARTLY -> Color.rgb(170, 110, 0)
            Status.NOT_FOUND -> Color.rgb(110, 110, 110)
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)) }
        body.addView(text(c.docName, 12f))
        body.addView(text(c.status.label, 13f, true).apply { setTextColor(color) })
        if (c.answer.isNotBlank()) body.addView(text(c.answer, 17f))
        for (qt in c.quotes) body.addView(text("“${qt.text}”\n— ${qt.location}", 13f).apply { setTypeface(typeface, Typeface.ITALIC) })
        c.howWorkedOut?.let { body.addView(text("How it was worked out:\n$it", 12f).apply { typeface = Typeface.MONOSPACE }) }
        c.missing?.let { body.addView(text(it, 13f)) }
        return MaterialCardView(this).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        }
    }

    // ---------------- Log (for measuring accuracy) ----------------

    private val logFile get() = File(filesDir, "qa_log.jsonl")

    private fun log(q: String, model: String, secs: Double, cards: List<AnswerCard>) {
        val entry = JsonObject(mapOf(
            "time" to JsonPrimitive(System.currentTimeMillis()),
            "model" to JsonPrimitive(model),
            "question" to JsonPrimitive(q),
            "seconds" to JsonPrimitive(secs),
            "cards" to JsonArray(cards.map { c ->
                JsonObject(mapOf(
                    "doc" to JsonPrimitive(c.docName), "status" to JsonPrimitive(c.status.name),
                    "answer" to JsonPrimitive(c.answer), "how" to JsonPrimitive(c.howWorkedOut),
                    "missing" to JsonPrimitive(c.missing),
                    "quotes" to JsonArray(c.quotes.map { JsonPrimitive("${it.text} [${it.location}]") }),
                ))
            }),
        ))
        logFile.appendText(entry.toString() + "\n")
    }

    private fun shareLog() {
        if (!logFile.exists()) { askStatus.text = "No questions asked yet."; return }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, logFile.readText().takeLast(200_000))
        }, "Share DocRe Q&A log"))
    }

    @Deprecated("Simple file picking without the activity-result library")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK || data == null) return
        when (requestCode) {
            pickModel -> data.data?.let { importModel(it) }
            pickDoc -> {
                val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
                uris.forEach { addDocument(it) }
            }
        }
    }
}
