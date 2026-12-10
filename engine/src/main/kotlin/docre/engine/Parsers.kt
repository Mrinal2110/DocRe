package docre.engine

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.File
import java.time.LocalDate
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/** Reads text PDFs. Implemented on Android with PdfBox-Android; the engine itself has no PDF code. */
fun interface PdfReader {
    /** Returns the text of each page, in order. */
    fun pages(file: File): List<String>
}

/** A spreadsheet or CSV sheet. Cells are raw strings. */
data class Table(val name: String, val headers: List<String>, val rows: List<List<String>>)

/**
 * Part 1 (reading): turns a file into paragraphs, each with its page / section / paragraph number.
 * Spreadsheet rows become one line of text each ("Product: Tea; Price: 40"), referenced by sheet and row.
 */
object Parsers {
    val supported = setOf("txt", "md", "csv", "tsv", "docx", "xlsx", "pdf")

    fun parse(file: File, pdf: PdfReader?): List<TextBlock> = when (file.extension.lowercase()) {
        "txt", "md" -> parseTxt(file.readText())
        "csv", "tsv" -> rowsAsText(listOf(parseCsv(file.readText(), file.nameWithoutExtension)))
        "docx" -> parseDocx(file)
        "xlsx" -> rowsAsText(parseXlsx(file))
        "pdf" -> parsePdf(requireNotNull(pdf) { "PDF reading is not available" }.pages(file))
        else -> throw IllegalArgumentException("Unsupported file type: ${file.extension}")
    }

    /** Number of pages for the "long document" rule: real pages for PDFs, about 500 words a page otherwise. */
    fun pageCount(blocks: List<TextBlock>): Int =
        blocks.mapNotNull { it.ref.page }.maxOrNull() ?: maxOf(1, blocks.sumOf { Text.words(it.text).size } / 500)

    // ---------- TXT ----------

    fun parseTxt(text: String): List<TextBlock> = paragraphs(text).mapIndexed { i, p -> TextBlock(p, Ref(num = i + 1)) }

    private fun paragraphs(text: String) = text.replace("\r\n", "\n").split(Regex("\n\\s*\n"))
        .map { it.trim().replace(Regex("-\n(?=[a-z])"), "").replace(Regex("\\s*\n\\s*"), " ") }
        .filter { it.isNotEmpty() }

    // ---------- PDF ----------

    fun parsePdf(pages: List<String>): List<TextBlock> = pages.flatMapIndexed { i, page ->
        paragraphs(page).mapIndexed { j, p -> TextBlock(p, Ref(page = i + 1, num = j + 1)) }
    }

    // ---------- Spreadsheet rows ----------

    fun rowsAsText(tables: List<Table>): List<TextBlock> = tables.flatMap { t ->
        t.rows.mapIndexedNotNull { i, r ->
            val line = t.headers.zip(r).filter { it.second.isNotBlank() }.joinToString("; ") { "${it.first}: ${it.second}" }
            if (line.isBlank()) null else TextBlock(line, Ref(section = t.name, num = i + 2, unit = "Row"))
        }
    }

    // ---------- CSV ----------

    fun parseCsv(text: String, name: String): Table {
        val firstLine = text.lineSequence().firstOrNull().orEmpty()
        val delim = listOf(',', ';', '\t').maxBy { d -> firstLine.count { it == d } }
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        val s = text.removePrefix("\uFEFF")
        while (i < s.length) {
            val c = s[i]
            if (inQuotes) {
                if (c == '"' && i + 1 < s.length && s[i + 1] == '"') { cell.append('"'); i++ }
                else if (c == '"') inQuotes = false
                else cell.append(c)
            } else when (c) {
                '"' -> inQuotes = true
                delim -> { row += cell.toString(); cell.clear() }
                '\r' -> {}
                '\n' -> { row += cell.toString(); cell.clear(); rows += row; row = mutableListOf() }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row += cell.toString(); rows += row }
        return toTable(name, rows)
    }

    /** First non-empty row is the header row. Empty rows are dropped; short rows are padded. */
    private fun toTable(name: String, raw: List<List<String>>): Table {
        val rows = raw.map { r -> r.map { it.trim() } }.filter { r -> r.any { it.isNotEmpty() } }
        if (rows.isEmpty()) return Table(name, emptyList(), emptyList())
        val width = rows.maxOf { it.size }
        val headers = rows[0].let { h -> List(width) { i -> h.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: "Column ${i + 1}" } }
        val body = rows.drop(1).map { r -> List(width) { i -> r.getOrElse(i) { "" } } }
        return Table(name, headers, body)
    }

    // ---------- DOCX ----------

    fun parseDocx(file: File): List<TextBlock> = ZipFile(file).use { zip ->
        val xml = zip.read("word/document.xml") ?: throw IllegalArgumentException("Not a Word document")
        val blocks = mutableListOf<TextBlock>()
        var heading: String? = null
        var paraNo = 0
        var tableDepth = 0
        val para = StringBuilder()
        var style = ""
        val rowCells = mutableListOf<String>()
        var inText = false
        sax(xml, object : DefaultHandler() {
            override fun startElement(uri: String?, local: String, q: String?, a: Attributes) {
                when (local) {
                    "p" -> { para.clear(); style = "" }
                    "pStyle" -> style = a.getValue(W, "val") ?: ""
                    "t" -> inText = true
                    "tab" -> para.append('\t')
                    "br", "cr" -> para.append(' ')
                    "tbl" -> tableDepth++
                    "tr" -> rowCells.clear()
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inText) para.append(ch, start, length)
            }
            override fun endElement(uri: String?, local: String, q: String?) {
                when (local) {
                    "t" -> inText = false
                    "p" -> {
                        val text = para.toString().trim()
                        if (tableDepth > 0) { if (text.isNotEmpty()) rowCells += text; return }
                        if (text.isEmpty()) return
                        if (style.startsWith("Heading", true) || style.equals("Title", true)) {
                            heading = text; paraNo = 0
                        }
                        paraNo++
                        blocks += TextBlock(text, Ref(section = heading?.take(60), num = paraNo))
                    }
                    "tr" -> if (rowCells.isNotEmpty()) {
                        paraNo++
                        blocks += TextBlock(rowCells.joinToString(" | "), Ref(section = heading?.take(60), num = paraNo))
                    }
                    "tbl" -> tableDepth--
                }
            }
        })
        blocks
    }

    // ---------- XLSX ----------

    fun parseXlsx(file: File): List<Table> = ZipFile(file).use { zip ->
        val shared = mutableListOf<String>()
        zip.read("xl/sharedStrings.xml")?.let { xml ->
            val sb = StringBuilder(); var inT = false
            sax(xml, object : DefaultHandler() {
                override fun startElement(u: String?, l: String, q: String?, a: Attributes) {
                    if (l == "si") sb.clear(); if (l == "t") inT = true
                }
                override fun characters(ch: CharArray, s: Int, n: Int) { if (inT) sb.append(ch, s, n) }
                override fun endElement(u: String?, l: String, q: String?) {
                    if (l == "t") inT = false; if (l == "si") shared += sb.toString()
                }
            })
        }
        val dateStyles = readDateStyles(zip.read("xl/styles.xml"))
        val rels = mutableMapOf<String, String>()
        zip.read("xl/_rels/workbook.xml.rels")?.let { xml ->
            sax(xml, object : DefaultHandler() {
                override fun startElement(u: String?, l: String, q: String?, a: Attributes) {
                    if (l == "Relationship") rels[a.getValue("Id")] = a.getValue("Target")
                }
            })
        }
        val sheets = mutableListOf<Pair<String, String>>() // name to path
        sax(zip.read("xl/workbook.xml") ?: throw IllegalArgumentException("Not an Excel workbook"), object : DefaultHandler() {
            override fun startElement(u: String?, l: String, q: String?, a: Attributes) {
                if (l != "sheet") return
                val target = rels[a.getValue(R, "id")] ?: return
                val path = if (target.startsWith("/")) target.drop(1) else "xl/" + target.removePrefix("./")
                sheets += a.getValue("name") to path
            }
        })
        sheets.mapNotNull { (name, path) -> zip.read(path)?.let { toTable(name, readSheet(it, shared, dateStyles)) } }
            .filter { it.headers.isNotEmpty() }
    }

    private fun readSheet(xml: ByteArray, shared: List<String>, dateStyles: Set<Int>): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = sortedMapOf<Int, String>()
        var type = ""; var styleIdx = -1; var col = 0
        val v = StringBuilder(); var inV = false
        sax(xml, object : DefaultHandler() {
            override fun startElement(u: String?, l: String, q: String?, a: Attributes) {
                when (l) {
                    "row" -> row = sortedMapOf()
                    "c" -> {
                        type = a.getValue("t") ?: "n"; styleIdx = a.getValue("s")?.toIntOrNull() ?: -1
                        col = a.getValue("r")?.let { colIndex(it) } ?: (row.keys.lastOrNull()?.plus(1) ?: 0)
                        v.clear()
                    }
                    "v", "t" -> inV = true
                }
            }
            override fun characters(ch: CharArray, s: Int, n: Int) { if (inV) v.append(ch, s, n) }
            override fun endElement(u: String?, l: String, q: String?) {
                when (l) {
                    "v", "t" -> inV = false
                    "c" -> {
                        val raw = v.toString()
                        row[col] = when (type) {
                            "s" -> shared.getOrElse(raw.toIntOrNull() ?: -1) { "" }
                            "b" -> if (raw == "1") "TRUE" else "FALSE"
                            "n" -> if (styleIdx in dateStyles) excelDate(raw) else cleanNumber(raw)
                            else -> raw
                        }
                    }
                    "row" -> if (row.isNotEmpty()) rows += List(row.lastKey() + 1) { row[it] ?: "" }
                }
            }
        })
        return rows
    }

    /** Excel stores numbers like 0.30000000000000004; trim to 10 significant decimals. */
    private fun cleanNumber(raw: String): String {
        val d = raw.toDoubleOrNull() ?: return raw
        if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) return d.toLong().toString()
        return java.math.BigDecimal(d).round(java.math.MathContext(12)).stripTrailingZeros().toPlainString()
    }

    private fun excelDate(raw: String): String {
        val d = raw.toDoubleOrNull() ?: return raw
        return LocalDate.of(1899, 12, 30).plusDays(d.toLong()).toString()
    }

    private fun readDateStyles(xml: ByteArray?): Set<Int> {
        if (xml == null) return emptySet()
        val customDate = mutableSetOf<Int>()
        val xfFormats = mutableListOf<Int>()
        var inCellXfs = false
        sax(xml, object : DefaultHandler() {
            override fun startElement(u: String?, l: String, q: String?, a: Attributes) {
                when (l) {
                    "numFmt" -> {
                        val code = a.getValue("formatCode").orEmpty().lowercase().replace(Regex("\\[[^]]*]|\"[^\"]*\""), "")
                        if (code.contains('d') || code.contains('y')) a.getValue("numFmtId")?.toIntOrNull()?.let { customDate += it }
                    }
                    "cellXfs" -> inCellXfs = true
                    "xf" -> if (inCellXfs) xfFormats += a.getValue("numFmtId")?.toIntOrNull() ?: 0
                }
            }
            override fun endElement(u: String?, l: String, q: String?) { if (l == "cellXfs") inCellXfs = false }
        })
        return xfFormats.withIndex().filter { (_, f) -> f in 14..22 || f in 45..47 || f in customDate }.map { it.index }.toSet()
    }

    private fun colIndex(ref: String): Int {
        var n = 0
        for (ch in ref) { if (!ch.isLetter()) break; n = n * 26 + (ch.uppercaseChar() - 'A' + 1) }
        return n - 1
    }

    // ---------- helpers ----------

    private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val MAX_ENTRY = 200L * 1024 * 1024

    private fun ZipFile.read(name: String): ByteArray? {
        val e = getEntry(name) ?: return null
        getInputStream(e).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf); if (n < 0) break
                total += n; require(total <= MAX_ENTRY) { "File part too large: $name" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun sax(xml: ByteArray, handler: DefaultHandler) {
        val f = SAXParserFactory.newInstance()
        f.isNamespaceAware = true
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        f.newSAXParser().parse(ByteArrayInputStream(xml), handler)
    }
}
