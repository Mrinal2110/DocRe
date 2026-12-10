package docre.app.ui

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import docre.app.Engine
import docre.app.R
import docre.engine.ChatReply
import docre.engine.Library
import docre.engine.Match
import docre.engine.Pointer
import docre.engine.ReplyKind
import docre.engine.ShownPassage
import docre.engine.SmallTalk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Tab 2: chat (part 8). The user's question on the right; DocRe's reply on the left: a short fixed line,
 * then up to 3 passages in the document's own words. Tapping a passage's reference opens its whole paragraph.
 */
class ChatScreen(private val ui: Ui, private val engine: Engine, private val scope: CoroutineScope) {
    private var lastQuestion: String? = null
    private val messages = LinearLayout(ui.ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(14), 0, ui.dp(14), ui.dp(12)) }
    private val scroll = ScrollView(ui.ctx).apply { addView(messages); isFillViewport = true }
    private val banner = ui.text("", 13f, ui.redDark).apply {
        background = ui.rounded(ui.redSoft, 0); setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8)); visibility = View.GONE
    }
    private val input = EditText(ui.ctx).apply {
        hint = "Ask about your files"; textSize = 16f; maxLines = 4
        background = ui.rounded(ui.card, 24, ui.line); setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(12))
        imeOptions = EditorInfo.IME_ACTION_SEND; setRawInputType(android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
    }
    private val sendButton = ImageButton(ui.ctx).apply {
        setImageResource(R.drawable.ic_send); contentDescription = "Send"
        background = ui.rounded(ui.red, 24); imageTintList = android.content.res.ColorStateList.valueOf(ui.card)
        setOnClickListener { send() }
    }

    val view: View = LinearLayout(ui.ctx).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(ui.offWhite)
        addView(LinearLayout(ui.ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.title("Chat"), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ui.text("New chat", 14f, ui.red, bold = true).apply {
                setPadding(ui.dp(16), ui.dp(16), ui.dp(20), ui.dp(8))
                setOnClickListener { lastQuestion = null; messages.removeAllViews(); greet() }
            })
        })
        addView(banner, MATCH_PARENT, WRAP_CONTENT)
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(LinearLayout(ui.ctx).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(10))
            addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(sendButton, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)).apply { marginStart = ui.dp(8) })
        })
    }

    init { greet() }

    private fun greet() = bot(ui.text(SmallTalk.HELLO, 15f))

    /** Shows which files are still being read. */
    fun refresh() {
        val reading = engine.documents().filter { it.status == Library.READING }
        banner.visibility = if (reading.isEmpty()) View.GONE else View.VISIBLE
        banner.text = "Still reading ${reading.joinToString(", ") { it.name }}…"
    }

    private fun send() {
        val q = input.text.toString().trim()
        if (q.isEmpty() || !sendButton.isEnabled) return
        input.setText("")
        user(q)
        if (!engine.readyToAnswer) { bot(ui.text("First get the answer-finder in Files (one time, ${docre.app.platform.AnswerFinderFiles.SIZE_LABEL}).", 15f)); return }
        sendButton.isEnabled = false; sendButton.alpha = 0.4f
        val thinking = ui.text("Reading your files…", 14f, ui.inkSoft).apply { setPadding(ui.dp(6), ui.dp(8), 0, ui.dp(8)) }
        messages.addView(thinking); scrollDown()
        scope.launch {
            try {
                val reply = engine.ask(q, lastQuestion)
                if (reply.kind != ReplyKind.SMALL_TALK) lastQuestion = q
                messages.removeView(thinking)
                bot(replyView(reply))
            } catch (e: Exception) {
                messages.removeView(thinking)
                bot(ui.text("Something went wrong: ${e.message}", 15f))
            } finally {
                sendButton.isEnabled = true; sendButton.alpha = 1f
            }
        }
    }

    private fun user(q: String) {
        val t = ui.text(q, 15f, ui.card).apply { background = ui.rounded(ui.red, 18); setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10)) }
        messages.addView(LinearLayout(ui.ctx).apply {
            gravity = Gravity.END; setPadding(ui.dp(56), ui.dp(10), 0, ui.dp(4))
            addView(t, WRAP_CONTENT, WRAP_CONTENT)
        }, MATCH_PARENT, WRAP_CONTENT)
        scrollDown()
    }

    private fun bot(content: View) {
        content.background = ui.rounded(ui.card, 18, ui.line)
        content.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        messages.addView(LinearLayout(ui.ctx).apply {
            setPadding(0, ui.dp(6), ui.dp(24), ui.dp(4))
            addView(content, MATCH_PARENT, WRAP_CONTENT)
        }, MATCH_PARENT, WRAP_CONTENT)
        scrollDown()
    }

    private fun replyView(r: ChatReply): View {
        val box = LinearLayout(ui.ctx).apply { orientation = LinearLayout.VERTICAL }
        box.addView(ui.text(r.text, 15f, ui.ink, bold = r.kind == ReplyKind.NOT_PROVIDED))
        r.passages.forEach { box.addView(passageView(it)) }
        if (r.kind == ReplyKind.FOUND && r.notSure) box.addView(note("Not fully sure. A full check online is coming in a later version."))
        if (r.pointers.isNotEmpty()) {
            box.addView(note("You could look here:"))
            r.pointers.forEach { box.addView(pointerView(it)) }
        }
        if (r.kind == ReplyKind.FOUND && r.cloudDocs.isNotEmpty()) box.addView(note(docre.engine.Presenter.cloudLine(r.cloudDocs)))
        if (r.kind == ReplyKind.FOUND && r.stillReading.isNotEmpty()) box.addView(note("Still reading ${r.stillReading.joinToString(", ")}; ask again later for answers from it."))
        return box
    }

    private fun note(s: String) = ui.text(s, 13f, ui.inkSoft).apply { setPadding(0, ui.dp(10), 0, 0) }

    private fun passageView(p: ShownPassage): View {
        val direct = p.match == Match.DIRECT
        val col = LinearLayout(ui.ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.rounded(if (direct) ui.redSoft else ui.offWhite, 14)
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
        }
        col.addView(LinearLayout(ui.ctx).apply { addView(ui.pill(p.match.label, filled = direct)) })
        val quoted = SpannableString(p.text)
        if (p.highlightStart >= 0 && p.highlightEnd <= p.text.length) {
            quoted.setSpan(StyleSpan(Typeface.BOLD), p.highlightStart, p.highlightEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            quoted.setSpan(BackgroundColorSpan(ui.highlight), p.highlightStart, p.highlightEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        col.addView(ui.text(quoted, 15f).apply { setPadding(0, ui.dp(8), 0, ui.dp(6)); setTextIsSelectable(true) })
        col.addView(reference(p.docName, p.ref.label(), p.paragraph))
        return LinearLayout(ui.ctx).apply { setPadding(0, ui.dp(10), 0, 0); addView(col, MATCH_PARENT, WRAP_CONTENT) }
    }

    private fun pointerView(p: Pointer): View = LinearLayout(ui.ctx).apply {
        orientation = LinearLayout.VERTICAL; setPadding(0, ui.dp(6), 0, 0)
        addView(reference(p.docName, p.ref.label(), p.paragraph))
    }

    /** "file.pdf · Page 2 · Para 3 ›": tap to show or hide the whole paragraph, exactly as in the file. */
    private fun reference(doc: String, where: String, paragraph: String): View {
        val full = ui.text(paragraph, 14f, ui.ink).apply {
            background = ui.rounded(ui.card, 10, ui.line); setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
            visibility = View.GONE; setTextIsSelectable(true)
        }
        val link: TextView = ui.text("$doc · $where  ›", 13f, ui.red, bold = true)
        link.setOnClickListener {
            val open = full.visibility != View.VISIBLE
            full.visibility = if (open) View.VISIBLE else View.GONE
            link.text = "$doc · $where  ${if (open) "⌄" else "›"}"
        }
        return LinearLayout(ui.ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(link)
            addView(full, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = ui.dp(6) })
        }
    }

    private fun scrollDown() = scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
}
