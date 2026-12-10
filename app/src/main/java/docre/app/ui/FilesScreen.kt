package docre.app.ui

import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import docre.app.Engine
import docre.app.R
import docre.app.platform.AnswerFinderFiles
import docre.engine.DocInfo
import docre.engine.Library

/** Tab 1: the user's files. "+" adds files; each card shows reading / ready / long; × removes. */
class FilesScreen(private val ui: Ui, private val engine: Engine, private val pickFiles: () -> Unit) {
    private val list = LinearLayout(ui.ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(96)) }
    private val setup = LinearLayout(ui.ctx).apply { orientation = LinearLayout.VERTICAL }

    val view: View = FrameLayout(ui.ctx).apply {
        setBackgroundColor(ui.offWhite)
        addView(ScrollView(ui.ctx).apply {
            addView(LinearLayout(ui.ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(ui.title("Files"))
                addView(setup)
                addView(list)
            })
        }, MATCH_PARENT, MATCH_PARENT)
        addView(FloatingActionButton(ui.ctx).apply {
            setImageResource(R.drawable.ic_add); contentDescription = "Add files"
            ui.tint(this, ui.red); imageTintList = android.content.res.ColorStateList.valueOf(ui.card)
            setOnClickListener { pickFiles() }
        }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, ui.dp(20), ui.dp(20)) })
    }

    fun refresh() {
        refreshSetup()
        list.removeAllViews()
        val docs = engine.documents()
        if (docs.isEmpty()) {
            list.addView(ui.text("No files yet.\nTap + to add a PDF, Word or text file.", 15f, ui.inkSoft).apply {
                gravity = Gravity.CENTER; setPadding(0, ui.dp(64), 0, 0)
            })
        }
        docs.forEach { list.addView(card(it)) }
        // Licence credit for the answer-finder model (CC BY 4.0 asks for it).
        list.addView(ui.text("Answer-finder: deepset/bert-base-uncased-squad2, CC BY 4.0", 11f, ui.inkSoft).apply {
            gravity = Gravity.CENTER; setPadding(0, ui.dp(32), 0, 0)
        })
    }

    /** One line and a button until the answer-finder is on the phone. */
    private fun refreshSetup() {
        setup.removeAllViews()
        if (engine.readyToAnswer) return
        val box = LinearLayout(ui.ctx).apply {
            orientation = LinearLayout.VERTICAL; background = ui.rounded(ui.redSoft)
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        }
        val pct = engine.downloadPercent
        box.addView(ui.text(when {
            pct != null -> "Getting the answer-finder… $pct%"
            engine.downloadFailed -> "Download failed. Check your connection and try again."
            else -> "One-time setup: get the answer-finder (${AnswerFinderFiles.SIZE_LABEL}). Then everything works offline."
        }, 14f, ui.redDark))
        if (pct != null) box.addView(ProgressBar(ui.ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = pct; progressTintList = android.content.res.ColorStateList.valueOf(ui.red)
        })
        else box.addView(MaterialButton(ui.ctx).apply {
            text = "Download"; isAllCaps = false; ui.tint(this, ui.red); setOnClickListener { engine.downloadAnswerFinder() }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = ui.dp(8) })
        setup.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(12)) })
    }

    private fun card(d: DocInfo): View {
        val (status, color) = when {
            d.status == Library.READING -> "Reading…" to ui.red
            d.status == Library.FAILED -> "Couldn't read: ${d.error}" to ui.redDark
            d.isLong -> "${d.pages} pages · long, answered online" to ui.inkSoft
            else -> "Ready · ${d.pages} ${if (d.pages == 1) "page" else "pages"}" to ui.inkSoft
        }
        val row = LinearLayout(ui.ctx).apply {
            gravity = Gravity.CENTER_VERTICAL; background = ui.rounded(ui.card, 16, ui.line)
            setPadding(ui.dp(14), ui.dp(12), ui.dp(6), ui.dp(12))
        }
        row.addView(ui.text(d.name.substringAfterLast('.', "").uppercase().take(4), 11f, ui.red, bold = true).apply {
            gravity = Gravity.CENTER; background = ui.rounded(ui.redSoft, 10)
        }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
        row.addView(LinearLayout(ui.ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(ui.dp(12), 0, ui.dp(4), 0)
            addView(ui.text(d.name, 15f, ui.ink, bold = true).apply { maxLines = 2 })
            addView(ui.text(status, 13f, color))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (d.status == Library.READING) row.addView(ProgressBar(ui.ctx).apply {
            isIndeterminate = true; indeterminateTintList = android.content.res.ColorStateList.valueOf(ui.red)
        }, LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
        else row.addView(ImageButton(ui.ctx).apply {
            setImageResource(R.drawable.ic_close); contentDescription = "Remove ${d.name}"
            setBackgroundColor(0); imageTintList = android.content.res.ColorStateList.valueOf(ui.inkSoft)
            setOnClickListener {
                AlertDialog.Builder(ui.ctx).setTitle("Remove “${d.name}”?")
                    .setPositiveButton("Remove") { _, _ -> engine.remove(d.id) }
                    .setNegativeButton("Keep", null).show()
            }
        })
        return LinearLayout(ui.ctx).apply { setPadding(0, ui.dp(5), 0, ui.dp(5)); addView(row, MATCH_PARENT, WRAP_CONTENT) }
    }
}
