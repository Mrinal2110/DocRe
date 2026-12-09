package docre.engine

/** A column as stored in SQLite: [name] is the SQL name, [header] the original spreadsheet header. */
data class ColumnInfo(val name: String, val header: String, val type: String)

data class TableInfo(val name: String, val sheet: String, val rowCount: Int, val columns: List<ColumnInfo>)

/**
 * Stores each spreadsheet / CSV table as a typed SQLite table, one database file per document,
 * so model-written SQL can only ever see that document's tables.
 */
object Tables {
    private val KEYWORDS = setOf(
        "select", "from", "where", "group", "order", "by", "limit", "table", "index", "join", "on", "as", "and",
        "or", "not", "null", "case", "when", "then", "else", "end", "values", "date", "time", "in", "is", "like",
        "between", "having", "distinct", "union", "all", "default", "check", "key", "primary", "references",
    )

    fun sqlName(raw: String, taken: Set<String>): String {
        var n = raw.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
        if (n.isEmpty()) n = "col"
        if (n[0].isDigit()) n = "c_$n"
        if (n in KEYWORDS) n += "_"
        var out = n; var i = 2
        while (out in taken) out = "${n}_${i++}"
        return out
    }

    /** Parses "1,234.50", "$12", "₹ 99", "15%" as numbers; returns null for anything else. */
    fun number(s: String): Double? {
        val t = s.trim().removePrefix("$").removePrefix("₹").removePrefix("€").removePrefix("£").trim()
            .removeSuffix("%").replace(",", "")
        if (t.isEmpty() || !Regex("-?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?").matches(t)) return null
        return t.toDoubleOrNull()
    }

    fun write(db: Db, tables: List<Table>): List<TableInfo> {
        db.exec("CREATE TABLE IF NOT EXISTS _columns (table_name TEXT, sheet TEXT, row_count INTEGER, ord INTEGER, column_name TEXT, header TEXT, type TEXT)")
        val stored = writeTables(db, tables)
        return combine(db, stored)
    }

    /**
     * Small models write poor joins, so lookup sheets are pre-joined: when sheet A and sheet B share a
     * column that is unique in B (like SKU in a product list), a view "a_with_b" adds B's columns to A.
     * The model then sees the view instead of A, and queries one table.
     */
    private fun combine(db: Db, tables: List<TableInfo>): List<TableInfo> {
        val out = tables.toMutableList()
        for (a in tables) for (b in tables) {
            if (a === b) continue
            val key = a.columns.map { it.name }.firstOrNull { k -> b.columns.any { it.name == k } && isUniqueKey(db, b.name, k) && !isUniqueKey(db, a.name, k) } ?: continue
            if (out.any { it.name.startsWith("${a.name}_with_") }) continue
            val extra = b.columns.filter { c -> a.columns.none { it.name == c.name } }
            val view = "${a.name}_with_${b.name}"
            db.exec("CREATE VIEW \"$view\" AS SELECT a.*${extra.joinToString("") { ", b.\"${it.name}\"" }} FROM \"${a.name}\" a LEFT JOIN \"${b.name}\" b ON a.\"$key\" = b.\"$key\"")
            val cols = a.columns + extra
            cols.forEachIndexed { i, c -> db.exec("INSERT INTO _columns VALUES (?,?,?,?,?,?,?)", listOf(view, "${a.sheet} + ${b.sheet}", a.rowCount, i, c.name, c.header, c.type)) }
            db.exec("INSERT INTO _columns VALUES (?,?,?,?,?,?,?)", listOf(a.name, a.sheet, a.rowCount, -1, "_hidden", "", ""))
            out[out.indexOfFirst { it.name == a.name }] = TableInfo(view, "${a.sheet} + ${b.sheet}", a.rowCount, cols)
        }
        return out
    }

    private fun isUniqueKey(db: Db, table: String, col: String): Boolean {
        val r = db.query("SELECT COUNT(*), COUNT(DISTINCT \"$col\"), COUNT(\"$col\") FROM \"$table\"").rows[0]
        return r[0] == r[1] && r[0] == r[2] && (r[0] as Long) > 0
    }

    private fun writeTables(db: Db, tables: List<Table>): List<TableInfo> {
        val usedTables = mutableSetOf("_columns")
        return tables.filter { it.rows.isNotEmpty() }.map { t ->
            val tName = sqlName(t.name, usedTables).also { usedTables += it }
            val used = mutableSetOf<String>()
            val cols = t.headers.mapIndexed { i, h ->
                val values = t.rows.map { it[i] }.filter { it.isNotBlank() }
                val nums = values.map { number(it) }
                val type = when {
                    values.isEmpty() -> "TEXT"
                    values.all { v -> number(v)?.let { it == Math.rint(it) && !v.contains('.') } == true } -> "INTEGER"
                    nums.all { it != null } -> "REAL"
                    else -> "TEXT"
                }
                ColumnInfo(sqlName(h, used).also { used += it }, h, type)
            }
            val ddl = cols.joinToString(", ") { c -> "\"${c.name}\" ${c.type}" + if (c.type == "TEXT") " COLLATE NOCASE" else "" }
            db.exec("CREATE TABLE \"$tName\" ($ddl)")
            val insert = "INSERT INTO \"$tName\" VALUES (${cols.joinToString(",") { "?" }})"
            for (r in t.rows) {
                db.exec(insert, cols.mapIndexed { i, c ->
                    val v = r[i].trim()
                    when {
                        v.isEmpty() -> null
                        c.type == "INTEGER" -> number(v)!!.toLong()
                        c.type == "REAL" -> number(v)
                        else -> v
                    }
                })
            }
            cols.forEachIndexed { i, c ->
                db.exec("INSERT INTO _columns VALUES (?,?,?,?,?,?,?)", listOf(tName, t.name, t.rows.size, i, c.name, c.header, c.type))
            }
            TableInfo(tName, t.name, t.rows.size, cols)
        }
    }

    fun read(db: Db): List<TableInfo> {
        val all = db.query("SELECT table_name, sheet, row_count, column_name, header, type FROM _columns ORDER BY rowid").rows
        val hidden = all.filter { it[3] == "_hidden" }.map { it[0] }.toSet()
        val rows = all.filter { it[0] !in hidden && it[3] != "_hidden" }
        return rows.groupBy { it[0] as String }.map { (name, cs) ->
            TableInfo(name, cs[0][1] as String, (cs[0][2] as Long).toInt(), cs.map { ColumnInfo(it[3] as String, it[4] as String, it[5] as String) })
        }
    }

    /** Compact description of the tables for the model: columns, types, example or allowed values. */
    fun describe(db: Db, tables: List<TableInfo>): String = buildString {
        for (t in tables) {
            append("TABLE ${t.name} (sheet \"${t.sheet}\", ${t.rowCount} rows)\n")
            for (c in t.columns) {
                append("  ${c.name} ${c.type}")
                if (c.header != c.name) append("  -- \"${c.header}\"")
                if (c.type == "TEXT") {
                    val distinct = db.query("SELECT DISTINCT \"${c.name}\" FROM \"${t.name}\" WHERE \"${c.name}\" IS NOT NULL LIMIT 41").rows.map { it[0].toString() }
                    if (distinct.size <= 40 && distinct.sumOf { it.length } < 800) append("  values: ${distinct.joinToString(", ") { "'$it'" }}")
                    else append("  e.g. ${distinct.take(3).joinToString(", ") { "'$it'" }}")
                } else {
                    val mm = db.query("SELECT MIN(\"${c.name}\"), MAX(\"${c.name}\") FROM \"${t.name}\"").rows[0]
                    append("  range ${fmt(mm[0])} to ${fmt(mm[1])}")
                }
                append('\n')
            }
        }
        val shared = tables.flatMap { t -> t.columns.map { it.name to t.name } }.groupBy({ it.first }, { it.second }).filter { it.value.size > 1 }
        for ((col, ts) in shared) append("JOIN: ${ts.joinToString(" and ")} share column $col (prefer a combined _with_ table)\n")
    }

    fun fmt(v: Any?): String = when (v) {
        null -> "none"
        is Double -> if (v == Math.rint(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString()
                     else java.math.BigDecimal(v).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        else -> v.toString()
    }
}
