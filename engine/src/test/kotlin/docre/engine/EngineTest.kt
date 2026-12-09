package docre.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EngineTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun resource(name: String): File =
        File(tmp.root, name).also { f -> javaClass.getResourceAsStream("/$name")!!.use { i -> f.outputStream().use { i.copyTo(it) } } }

    private fun gold(id: String) = javaClass.getResourceAsStream("/gold_inventory.jsonl")!!.bufferedReader().readLines()
        .map { Json.parseToJsonElement(it).jsonObject }.first { it["id"]!!.jsonPrimitive.content == id }

    @Test fun xlsxParsesBothSheets() {
        val tables = Parsers.parseXlsx(resource("inventory_synthetic.xlsx"))
        assertEquals(listOf("Products", "Weekly Sales"), tables.map { it.name })
        assertEquals(listOf("SKU", "Product", "Category", "Unit Cost", "Unit Price", "Stock On Hand", "Reorder Level"), tables[0].headers)
        assertEquals(30, tables[0].rows.size)
        assertEquals(60, tables[1].rows.size)
    }

    /** If the model writes the right SQL, the stored tables give exactly the gold answers. */
    @Test fun goldMathsIsExactFromStoredTables() {
        val db = JdbcDb(File(tmp.root, "t.db").path, false)
        val info = Tables.write(db, Parsers.parseXlsx(resource("inventory_synthetic.xlsx")))
        assertEquals(listOf("products", "weekly_sales_with_products"), info.map { it.name })
        fun one(sql: String) = db.query(sql).rows[0][0]
        fun col(sql: String) = db.query(sql).rows.map { it[0] }
        assertEquals(30L, one("SELECT COUNT(*) FROM products"))
        assertEquals("Detergent 1kg", one("SELECT p.product FROM weekly_sales s JOIN products p ON p.sku = s.sku GROUP BY p.product ORDER BY SUM(s.units_sold * p.unit_price) DESC LIMIT 1"))
        assertEquals(93145.86, Tables.fmt(one("SELECT SUM(s.units_sold * (p.unit_price - p.unit_cost)) FROM weekly_sales s JOIN products p ON p.sku = s.sku")).toDouble(), 0.001)
        assertEquals(listOf("Detergent 1kg", "Ghee 500ml", "Oat Cookies 300g"), col("SELECT product FROM products WHERE stock_on_hand <= reorder_level ORDER BY product"))
        assertEquals(emptyList<Any?>(), col("SELECT product FROM products WHERE stock_on_hand = 0"))
        assertEquals(102L, one("SELECT SUM(units_sold) FROM weekly_sales s JOIN products p ON p.sku = s.sku WHERE p.category = 'dairy' AND s.week = 'week 49'"))
        assertEquals("158.91", Tables.fmt(one("SELECT AVG(unit_price) FROM products WHERE category = 'Beverages'")))
        assertEquals("31.8", Tables.fmt(one("SELECT ROUND((unit_price - unit_cost) / unit_price * 100, 1) FROM products WHERE product = 'Paneer 200g'")))
        assertEquals(105L, one("SELECT stock_on_hand FROM products WHERE product = 'paneer 200g'"))
        val schema = Tables.describe(db, info)
        assertTrue(schema, schema.contains("TABLE weekly_sales_with_products"))
        assertTrue(schema, schema.contains("values: 'Beverages', 'Snacks', 'Dairy', 'Household', 'Personal Care'"))
    }

    private fun library(llm: Llm) = Library(File(tmp.root, "lib"), jdbcFactory, { llm })

    @Test fun tableQuestionEndToEnd() {
        val llm = FakeLlm { _, user ->
            when {
                "total profit" in user -> """{"table": "weekly_sales_with_products", "calculate": "sum", "of": "units_sold * (unit_price - unit_cost)", "filters": [], "group_by": "", "order": "none", "limit": 0, "assumption": "Profit = units sold x (unit price - unit cost), both weeks"}"""
                "supplier" in user -> """{"table": "NONE", "assumption": "No supplier column"}"""
                else -> """{"status": "not_found", "answer": "", "sources": []}"""
            }
        }
        val lib = library(llm)
        val f = resource("inventory_synthetic.xlsx")
        lib.ingest(lib.add(f), f)
        val profit = lib.ask(gold("inv-03")["question"]!!.jsonPrimitive.content).single()
        assertEquals(Status.INFERRED, profit.status) // a formula the model chose
        assertTrue(profit.answer, profit.answer.endsWith(": 93145.86"))
        assertTrue(profit.howWorkedOut!!.contains("Assumption: Profit"))
        val supplier = lib.ask(gold("inv-09")["question"]!!.jsonPrimitive.content).single()
        assertEquals(Status.NOT_FOUND, supplier.status)
    }

    @Test fun planCompilesToSqlWithColumnComparisonsAndLatest() {
        val db = JdbcDb(File(tmp.root, "p.db").path, false)
        val info = Tables.write(db, Parsers.parseXlsx(resource("inventory_synthetic.xlsx")))
        val products = info.first { it.name == "products" }
        val sales = info.first { it.name == "weekly_sales_with_products" }
        val low = TableAnswerer.Plan(products, "list", "product", listOf(Triple("stock_on_hand", "<=", "reorder_level")), null, "none", 0, "")
        val (sql, args) = TableAnswerer(FakeLlm { _, _ -> "" }).compile(low)
        assertEquals(listOf("Detergent 1kg", "Ghee 500ml", "Oat Cookies 300g"), db.query(sql, args).rows.map { it[0] })
        val latest = TableAnswerer.Plan(sales, "sum", "units_sold", listOf(Triple("category", "=", "dairy"), Triple("week", "=", "latest")), null, "none", 0, "")
        val (sql2, args2) = TableAnswerer(FakeLlm { _, _ -> "" }).compile(latest)
        assertEquals(102L, db.query(sql2, args2).rows[0][0])
        assertTrue(TableAnswerer.grammar(info).contains("c0 ::= \"sku\" | \"product\""))
    }

    @Test fun badSqlFallsBackAndWritesAreBlocked() {
        assertNull(TableAnswerer.validate("DROP TABLE products"))
        assertNull(TableAnswerer.validate("SELECT 1; DELETE FROM products"))
        assertNull(TableAnswerer.validate("WITH x AS (SELECT 1) INSERT INTO products VALUES (1)"))
        assertEquals("SELECT 1", TableAnswerer.validate(" SELECT 1; "))
        val path = File(tmp.root, "ro.db").path
        JdbcDb(path, false).apply { exec("CREATE TABLE t (a)"); close() }
        val ro = JdbcDb(path, true)
        assertTrue(runCatching { ro.exec("INSERT INTO t VALUES (1)") }.isFailure)
    }

    @Test fun textAnswerGetsVerbatimQuotesAndLabels() {
        val text = """
            Rama was the eldest son of King Dasharatha of Ayodhya and Queen Kausalya.

            The exile of Rama lasted fourteen years, spent in the forest of Dandaka.

            Bharata was the son of Kaikeyi.
        """.trimIndent()
        val f = File(tmp.root, "story.txt").apply { writeText(text) }
        val llm = FakeLlm { _, user ->
            when {
                "How long" in user -> """{"quotes": [{"passage": 1, "text": "The exile of Rama lasted fourteen years, spent in the forest of Dandaka."}], "status": "found", "answer": "The exile lasted fourteen years."}"""
                "Who is Rama" in user -> """{"quotes": [{"passage": 1, "text": "Rama was the eldest son of King Dasharatha of Ayodhya and Queen Kausalya"}], "status": "found", "answer": "Rama was the eldest son of King Dasharatha and Queen Kausalya."}"""
                "palace" in user -> """{"quotes": [{"passage": 1, "text": "The palace had 4000 rooms and golden towers."}], "status": "found", "answer": "The palace had 4000 rooms and golden towers built by Vishwakarma."}"""
                else -> """{"quotes": [{"passage": 1, "text": "The exile of Rama lasted fourteen years"}], "status": "found", "answer": "It was 16 years long."}"""
            }
        }
        val lib = library(llm)
        lib.ingest(lib.add(f), f)

        val exile = lib.ask("How long was the exile?").single()
        assertEquals(Status.FOUND, exile.status)
        assertTrue(exile.quotes.toString(), exile.quotes.any { text.contains(it.text) && it.text.contains("fourteen years") })

        val rama = lib.ask("Who is Rama?").single()
        assertEquals(Status.FOUND, rama.status)
        assertEquals("Paragraph 1", rama.quotes.first().location.substringBefore(" to"))

        // Made-up number: the quotes never say 16, so the answer is withheld.
        val wrong = lib.ask("What was the duration of the exile?").single()
        assertEquals(Status.NOT_FOUND, wrong.status)
        assertTrue(wrong.missing!!.contains("16"))

        // A quote that is not in the document is rejected, so the answer is withheld.
        val palace = lib.ask("Describe Rama's palace in Ayodhya").single()
        assertEquals(Status.NOT_FOUND, palace.status)
        assertEquals("", palace.answer)
    }

    @Test fun nothingMatchesMeansNotFoundWithoutCallingTheModel() {
        val f = File(tmp.root, "a.txt").apply { writeText("Apples are red.") }
        val llm = FakeLlm { _, _ -> error("model should not be called") }
        val lib = library(llm)
        lib.ingest(lib.add(f), f)
        assertEquals(Status.NOT_FOUND, lib.ask("Who won the cricket world cup?").single().status)
    }

    @Test fun twoDocumentsGiveTwoSeparateCards() {
        val a = File(tmp.root, "a.txt").apply { writeText("The warranty period is 12 months from purchase.") }
        val b = File(tmp.root, "b.txt").apply { writeText("Our warranty period is 24 months for all devices.") }
        val llm = FakeLlm { _, user ->
            val q = if ("12 months" in user) "The warranty period is 12 months from purchase." else "Our warranty period is 24 months for all devices."
            val n = if ("12 months" in user) "12 months" else "24 months"
            """{"quotes": [{"passage": 1, "text": "$q"}], "status": "found", "answer": "The warranty period is $n."}"""
        }
        val lib = library(llm)
        lib.ingest(lib.add(a), a); lib.ingest(lib.add(b), b)
        val cards = lib.ask("What is the warranty period?")
        assertEquals(listOf("a.txt", "b.txt"), cards.map { it.docName }.sorted())
        assertTrue(cards.all { it.status == Status.FOUND })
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
        assertEquals("Employees get 20 days.", d.blocks[1].text)
        assertEquals("Section \"Leave Policy\", paragraph 2", d.blocks[1].location)
        assertEquals("Grade | Days", d.blocks[2].text)
    }

    @Test fun searchMatchesOtherSpellingsOfNames() {
        val chunks = listOf(Chunk(1, 1, "King Dacaratha ruled Ayodhya with Kaucalya.", "P1"), Chunk(2, 1, "The forest was dark.", "P2"))
        val hits = Bm25(chunks).search("Who is Dasharatha's wife Kausalya?")
        assertEquals(1L, hits.first().chunk.id)
    }
}
