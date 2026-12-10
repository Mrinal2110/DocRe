package docre.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The chat layer with a stand-in answer-finder: one token per word, and the "model" points at the
 * word it was told to (or at "no answer"). Checks the rules, not the model's accuracy (see :eval:chatEval).
 */
class ChatTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Words become tokens; ids are positions in a growing vocabulary. */
    private class Words : QaTokenizer {
        val vocab = mutableListOf("[CLS]", "[SEP]")
        override val specials = 3
        override fun tokenize(text: String) = Regex("[A-Za-z0-9']+|[^\\sA-Za-z0-9']").findAll(text).map { m ->
            val w = m.value.lowercase(); if (w !in vocab) vocab += w
            Tok(vocab.indexOf(w), m.range.first, m.range.last + 1)
        }.toList()
        override fun pair(question: List<Tok>, passage: List<Tok>): Pair<LongArray, Int> {
            val ids = listOf(0L) + question.map { it.id.toLong() } + 1L
            return (ids + passage.map { it.id.toLong() } + 1L).toLongArray() to ids.size
        }
    }

    /** Points at the word [answers][question word] if the passage has it, else at "no answer". */
    private class Pointer(val words: Words, val answers: Map<String, String>) : QaNet {
        override fun run(inputIds: LongArray, attentionMask: LongArray, passageStart: Int): Pair<FloatArray, FloatArray> {
            val s = FloatArray(inputIds.size); val e = FloatArray(inputIds.size)
            val qWords = inputIds.take(passageStart).map { words.vocab[it.toInt()] }
            val target = answers.entries.firstOrNull { it.key in qWords }?.value
            val at = (passageStart until inputIds.size).firstOrNull { words.vocab[inputIds[it].toInt()] == target }
            if (at == null) { s[0] = 10f; e[0] = 10f } else { s[at] = 10f; e[at] = 10f }
            return s to e
        }
    }

    private val doc = """
        Ravi Kumar is the owner of the shop. The shop opened in 2019 in Pune.
        He sells tea and biscuits. Ravi Kumar pays a rent of 12000 rupees a month.
    """.trimIndent()

    private fun setup(answers: Map<String, String>, bookPages: Int = Library.BOOK_PAGES): Pair<Library, ChatAnswerer> {
        val words = Words()
        val chat = ChatAnswerer(ExtractiveReader(words, Pointer(words, answers)))
        val lib = Library(File(tmp.root, "lib"), DbFactory { p, ro -> JdbcDb(p, ro) }, null, bookPages)
        val f = File(tmp.root, "shop.txt").apply { writeText(doc) }
        lib.ingest(lib.add(f), f)
        return lib to chat
    }

    @Test fun directMatchShowsTheDocumentsOwnSentence() {
        val (lib, chat) = setup(mapOf("owner" to "ravi"))
        val r = lib.chat("Who is the owner of the shop?", null, chat)
        assertEquals(ReplyKind.FOUND, r.kind)
        assertEquals(ChatAnswerer.INTRO_DIRECT, r.text)
        val p = r.passages.first()
        assertEquals(Match.DIRECT, p.match)
        assertTrue(p.text, doc.contains(p.text))
        assertEquals("Ravi", p.text.substring(p.highlightStart, p.highlightEnd))
        assertEquals("shop.txt", p.docName)
        assertEquals("Para 1", p.ref.label())
        assertTrue(p.paragraph.contains(p.text))
        assertTrue(r.passages.size <= 3)
    }

    @Test fun wrongKindOfAnswerIsOnlyRelated() {
        // "How many" answered with a word that is not a number: shown, but never as a Direct match.
        val (lib, chat) = setup(mapOf("many" to "tea"))
        val r = lib.chat("How many things does the shop sell?", null, chat)
        assertTrue(r.passages.isNotEmpty())
        assertTrue(r.passages.none { it.match == Match.DIRECT })
        assertEquals(ChatAnswerer.INTRO_RELATED, r.text)
        assertTrue(r.notSure)
    }

    @Test fun nothingRelevantIsExactlyNotProvided() {
        val (lib, chat) = setup(emptyMap())
        val r = lib.chat("Who is the owner of the shop?", null, chat)
        assertEquals(ReplyKind.NOT_PROVIDED, r.kind)
        assertEquals("Not Provided in Docs", r.text)
        assertTrue(r.passages.isEmpty())
        // The paragraph about the owner is offered as a place to look, without claiming it answers.
        assertEquals("Para 1", r.pointers.single().ref.label())
        val none = lib.chat("What is the capital of France?", null, chat)
        assertEquals("Not Provided in Docs", none.text)
    }

    @Test fun longDocumentsGoToTheCloud() {
        val (lib, chat) = setup(mapOf("owner" to "ravi"), bookPages = 0)
        val r = lib.chat("Who is the owner of the shop?", null, chat)
        assertEquals(ReplyKind.NEEDS_CLOUD, r.kind)
        assertEquals(listOf("shop.txt"), r.cloudDocs)
        assertTrue(r.passages.isEmpty())
    }

    @Test fun stillReadingIsSaid() {
        val (lib, chat) = setup(emptyMap())
        lib.add(File(tmp.root, "second.txt").apply { writeText("Another file.") }, "second.txt")
        val r = lib.chat("Who is the owner of the shop?", null, chat)
        assertEquals(ReplyKind.STILL_READING, r.kind)
        assertEquals(listOf("second.txt"), r.stillReading)
    }

    @Test fun smallTalkAndFollowUps() {
        val (lib, chat) = setup(mapOf("rent" to "12000"))
        assertEquals(ReplyKind.SMALL_TALK, lib.chat("hello", null, chat).kind)
        assertEquals(ReplyKind.SMALL_TALK, lib.chat("Thank you!", null, chat).kind)
        assertEquals("What is Ravi Kumar's rent?", lib.resolvePronouns("What is his rent?", "Who is Ravi Kumar?"))
        val r = lib.chat("What is his rent?", "Who is Ravi Kumar?", chat)
        assertEquals(ReplyKind.FOUND, r.kind)
        assertTrue(r.passages.first().text.contains("12000"))
    }
}
