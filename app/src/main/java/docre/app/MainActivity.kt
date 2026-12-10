package docre.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomnavigation.BottomNavigationView
import docre.app.ui.ChatScreen
import docre.app.ui.FilesScreen
import docre.app.ui.Ui
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** One activity, two tabs: Files and Chat. All engine work goes through [Engine]. */
class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var engine: Engine
    private lateinit var files: FilesScreen
    private lateinit var chat: ChatScreen
    private val pickFiles = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = Ui(this)
        engine = Engine(this, scope)
        files = FilesScreen(ui, engine) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }, pickFiles)
        }
        chat = ChatScreen(ui, engine, scope)
        engine.onChange = { files.refresh(); chat.refresh() }
        engine.onError = { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }

        val pages = FrameLayout(this).apply { addView(files.view, MATCH_PARENT, MATCH_PARENT); addView(chat.view, MATCH_PARENT, MATCH_PARENT) }
        val nav = BottomNavigationView(this).apply {
            menu.add(0, 1, 0, "Files").setIcon(R.drawable.ic_files)
            menu.add(0, 2, 1, "Chat").setIcon(R.drawable.ic_chat)
            setBackgroundColor(ui.card)
            setOnItemSelectedListener { item -> show(item.itemId == 2); true }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(pages, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(nav, MATCH_PARENT, WRAP_CONTENT)
        })
        // Start on Chat once there are files to ask about.
        val startOnChat = engine.documents().isNotEmpty() && engine.readyToAnswer
        nav.selectedItemId = if (startOnChat) 2 else 1
        show(startOnChat)
        files.refresh(); chat.refresh()
    }

    private fun show(chatTab: Boolean) {
        files.view.visibility = if (chatTab) android.view.View.GONE else android.view.View.VISIBLE
        chat.view.visibility = if (chatTab) android.view.View.VISIBLE else android.view.View.GONE
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    @Deprecated("Simple file picking without the activity-result library")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != pickFiles || resultCode != Activity.RESULT_OK || data == null) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        uris.forEach { engine.add(it) }
    }
}
