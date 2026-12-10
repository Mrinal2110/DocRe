package docre.engine

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Parts 1, 2 and 4: reading files with page/paragraph references, passages, search. */
class ReadingTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun resource(name: String): File =
        File(tmp.root, name).also { f -> javaClass.getResourceAsStream("/$name")!!.use { i -> f.outputStream().use { i.copyTo(it) } } }

    @Test fun xlsxRowsBecomeTextWithSheetAndRow() {
        val tables = Parsers.parseXlsx(resource("inventory_synthetic.xlsx"))
        assertEquals(listOf("Products", "Weekly Sales"), tables.map { it.name })
        assertEquals(30, tables[0].rows.size)
        val rows = Parsers.rowsAsText(tables)
        assertEquals("Sheet “Products” · Row 2", rows[0].ref.label())
        assertEquals(true, rows[0].text.startsWith("SKU: "))
    }

    @Test fun pdfPagesAndParagraphsAreNumbered() {
        val blocks = Parsers.parsePdf(listOf("Intro line.\n\nSecond para\ncontinues here.", "Page two text."))
        assertEquals(listOf("Page 1 · Para 1", "Page 1 · Para 2", "Page 2 · Para 1"), blocks.map { it.ref.label() })
        assertEquals("Second para continues here.", blocks[1].text)
        assertEquals(2, Parsers.pageCount(blocks))
    }

    @Test fun csvAndDocxParse() {
        val csv = Parsers.parseCsv("Name,Note\n\"Smith, J\",\"said \"\"hi\"\"\"\nLee,ok\n", "people")
        assertEquals(listOf("Name", "Note"), csv.headers)
        assertEquals(listOf("Smith, J", "said \"hi\""), csv.rows[0])

        val docx = File(tmp.root, "d.docx")
        ZipOutputStream(docx.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("word/document.xml"))
            z.write("""<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Leave Policy</w:t></w:r></w:p>
                <w:p><w:r><w:t xml:space="preserve">Employees get </w:t></w:r><w:r><w:t>20 days.</w:t></w:r></w:p>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>Grade</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Days</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
                </w:body></w:document>""".toByteArray())
            z.closeEntry()
        }
        val d = Parsers.parseDocx(docx)
        assertEquals("Employees get 20 days.", d[1].text)
        assertEquals("Section “Leave Policy” · Para 2", d[1].ref.label())
        assertEquals("Grade | Days", d[2].text)
    }

    @Test fun passagesRememberWhereEachParagraphStarts() {
        val blocks = listOf(TextBlock("First paragraph.", Ref(page = 1, num = 1)), TextBlock("Second one here.", Ref(page = 2, num = 1)))
        val piece = Chunker.chunk(blocks).single()
        val c = Chunk(1, 1, piece.text, Chunk.decode(Chunk.encode(piece.parts)))
        val at = c.text.indexOf("Second")
        assertEquals("Page 2 · Para 1", c.refAt(at).label())
        assertEquals("Second one here.", c.paragraphAt(at))
        assertEquals("Page 1 · Para 1", c.refAt(0).label())
    }

    @Test fun searchMatchesOtherSpellingsOfNames() {
        val p = listOf(Chunk.Part(0, Ref(num = 1)))
        val chunks = listOf(Chunk(1, 1, "King Dacaratha ruled Ayodhya with Kaucalya.", p), Chunk(2, 1, "The forest was dark.", p))
        val hits = Bm25(chunks).search("Who is Dasharatha's wife Kausalya?")
        assertEquals(1L, hits.first().chunk.id)
    }
}
