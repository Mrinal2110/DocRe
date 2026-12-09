package docre.engine

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Answers numeric and list questions about spreadsheets.
 *
 * Small models write unreliable SQL, so the model only fills in a small query plan (which table,
 * what to calculate, of which columns, filters, grouping). A grammar built from this document's
 * real tables and columns means it cannot name a column that does not exist. Code turns the plan
 * into SQL and SQLite does all the arithmetic, so numbers are exact.
 */
class TableAnswerer(private val llm: Llm) {
    companion object {
        val SYSTEM = """
You answer questions about spreadsheet tables by filling in a query plan. You never calculate yourself.
Plan fields:
- reasoning: one short sentence: which columns and rows the question needs, and the formula if any.
- table: the one table to use, or "NONE" if the tables do not have the information (a missing column, or dates or items not in the data).
- calculate: "count", "sum", "average", "max", "min", or "list" (list the values of a column).
- of: a column, or a formula of columns such as "price * quantity".
- filters: conditions on rows. "value" can be a text, a number, another column name, or "latest" for the newest value of that column.
- group_by: a column to get one result per value of it, or "".
- order: "highest", "lowest" or "none". limit: how many results to keep, 0 for all.
- assumption: how you read the question, or "".
Tips: "how many units/items sold" is a sum of a quantity column; count only counts rows or different values.
To compare periods, calculate per period with group_by. Percentages and margins are multiplied by 100.

Example tables:
TABLE orders_with_customers: order_id INTEGER, customer TEXT, region TEXT values: 'North', 'South', amount REAL, qty INTEGER, month TEXT values: 'Jan', 'Feb', city TEXT
TABLE customers: customer TEXT, city TEXT, credit_limit REAL
Question: What is the total amount for the North region?
{"reasoning": "Total = sum of amount over rows where region is North.", "table": "orders_with_customers", "calculate": "sum", "of": "amount", "filters": [{"column": "region", "op": "=", "value": "North"}], "group_by": "", "order": "none", "limit": 0, "assumption": ""}
Question: Which customer spent the most?
{"reasoning": "Spending per customer = sum of amount grouped by customer, keep the highest one.", "table": "orders_with_customers", "calculate": "sum", "of": "amount", "filters": [], "group_by": "customer", "order": "highest", "limit": 1, "assumption": "Spending = total order amount"}
Question: Which customers have a credit limit below 500?
{"reasoning": "List customers whose credit_limit is below 500.", "table": "customers", "calculate": "list", "of": "customer", "filters": [{"column": "credit_limit", "op": "<", "value": 500}], "group_by": "", "order": "none", "limit": 0, "assumption": ""}
Question: How did sales change between months?
{"reasoning": "Sales per month = sum of amount * qty grouped by month.", "table": "orders_with_customers", "calculate": "sum", "of": "amount * qty", "filters": [], "group_by": "month", "order": "none", "limit": 0, "assumption": "Sales = amount x qty, per month"}
Question: What were the orders in March?
{"reasoning": "March is not in the month values Jan, Feb.", "table": "NONE", "assumption": "The data only has Jan and Feb"}
""".trim()

        /** Builds a grammar that only allows this document's tables, and each table's own columns. */
        fun grammar(tables: List<TableInfo>): String = buildString {
            append("root ::= \"{\" ws \"\\\"reasoning\\\":\" ws string \",\" ws \"\\\"table\\\":\" ws ( none")
            tables.indices.forEach { append(" | t$it") }
            append(" ) ws \"}\"\n")
            append("none ::= \"\\\"NONE\\\",\" ws \"\\\"assumption\\\":\" ws string\n")
            tables.forEachIndexed { i, t ->
                append("t$i ::= \"\\\"${t.name}\\\",\" ws \"\\\"calculate\\\":\" ws calc \",\" ws \"\\\"of\\\":\" ws \"\\\"\" e$i \"\\\"\" \",\" ws ")
                append("\"\\\"filters\\\":\" ws \"[\" ws ( f$i ( \",\" ws f$i )* )? ws \"]\" \",\" ws ")
                append("\"\\\"group_by\\\":\" ws ( \"\\\"\\\"\" | \"\\\"\" c$i \"\\\"\" ) \",\" ws ")
                append("\"\\\"order\\\":\" ws order \",\" ws \"\\\"limit\\\":\" ws lim \",\" ws \"\\\"assumption\\\":\" ws string\n")
                append("c$i ::= ${t.columns.joinToString(" | ") { "\"${it.name}\"" }}\n")
                append("e$i ::= x$i ( sp op sp x$i )*\n")
                append("x$i ::= c$i | num | \"(\" e$i \")\"\n")
                append("f$i ::= \"{\" ws \"\\\"column\\\":\" ws \"\\\"\" c$i \"\\\"\" \",\" ws \"\\\"op\\\":\" ws fop \",\" ws \"\\\"value\\\":\" ws ( string | jnum ) ws \"}\"\n")
            }
            append("""
calc ::= "\"count\"" | "\"sum\"" | "\"average\"" | "\"max\"" | "\"min\"" | "\"list\""
order ::= "\"highest\"" | "\"lowest\"" | "\"none\""
fop ::= "\"=\"" | "\"!=\"" | "\">\"" | "\"<\"" | "\">=\"" | "\"<=\"" | "\"contains\""
op ::= "+" | "-" | "*" | "/"
sp ::= " "?
lim ::= [0-9] [0-9]?
num ::= [0-9]+ ( "." [0-9]+ )?
jnum ::= "-"? num
""")
            append(Grammars.COMMON)
        }

        private val FORBIDDEN = Regex("\\b(insert|update|delete|drop|alter|create|attach|detach|pragma|replace|vacuum|reindex|load_extension|transaction|commit|savepoint)\\b", RegexOption.IGNORE_CASE)

        /** Returns the cleaned query, or null if it is not a single read-only SELECT. */
        fun validate(sql: String): String? {
            val s = sql.trim().trimEnd(';').trim()
            if (s.isEmpty() || s.contains(';')) return null
            if (!Regex("^(select|with)\\b", RegexOption.IGNORE_CASE).containsMatchIn(s)) return null
            if (FORBIDDEN.containsMatchIn(s)) return null
            return s
        }
    }

    data class Plan(
        val table: TableInfo, val calculate: String, val of: String, val filters: List<Triple<String, String, Any>>,
        val groupBy: String?, val order: String, val limit: Int, val assumption: String,
    )

    /** Returns null when the plan cannot be run, so the caller can fall back to text search. */
    fun answer(docName: String, question: String, db: Db, tables: List<TableInfo>, previous: String? = null): AnswerCard? {
        if (tables.isEmpty()) return null
        val user = buildString {
            append(Tables.describe(db, tables)).append('\n')
            previous?.let { append("Earlier in this conversation: $it\n") }
            append("Question: $question")
        }
        val obj = parseObject(llm.complete(SYSTEM, user, grammar(tables), 300)) ?: return null
        val tableName = obj["table"]?.jsonPrimitive?.contentOrNull ?: return null
        val assumption = obj["assumption"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        if (tableName == "NONE") return AnswerCard(docName, Status.NOT_FOUND, "",
            missing = "The tables in this document do not contain this information." + if (assumption.isNotEmpty()) " ($assumption)" else "")
        val plan = parsePlan(obj, tables.find { it.name == tableName } ?: return null, assumption)?.let { repair(db, it) } ?: return null
        val (sql, args) = compile(plan)
        val result = try { db.query(validate(sql) ?: return null, args) } catch (e: Exception) { return null }
        return card(docName, plan, result, sql, args)
    }

    private fun parsePlan(o: JsonObject, t: TableInfo, assumption: String): Plan? = runCatching {
        val cols = t.columns.map { it.name }.toSet()
        val filters = o["filters"]!!.jsonArray.map { f ->
            val fo = f.jsonObject
            val v = fo["value"]!!.jsonPrimitive
            Triple(fo["column"]!!.jsonPrimitive.content, fo["op"]!!.jsonPrimitive.content,
                if (v.isString) v.content else (v.content.toDoubleOrNull() ?: v.content) as Any)
        }.filter { it.first in cols }
        Plan(t, o["calculate"]!!.jsonPrimitive.content, o["of"]!!.jsonPrimitive.content, filters,
            o["group_by"]!!.jsonPrimitive.content.takeIf { it.isNotEmpty() && it in cols },
            o["order"]!!.jsonPrimitive.content, o["limit"]!!.jsonPrimitive.intOrNull ?: 0, assumption)
    }.getOrNull()

    /**
     * Small models often put a value on the wrong column ("product = Dairy" when Dairy is a category).
     * If a text value is not in the chosen column but is in exactly one other column, move the filter there.
     */
    private fun repair(db: Db, p: Plan): Plan {
        val textCols = p.table.columns.filter { it.type == "TEXT" }.map { it.name }
        fun has(col: String, v: String) = db.query("SELECT 1 FROM \"${p.table.name}\" WHERE \"$col\" = ? LIMIT 1", listOf(v)).rows.isNotEmpty()
        val cols = p.table.columns.map { it.name }.toSet()
        return p.copy(filters = p.filters.map { f ->
            val (c, op, v) = f
            if (op != "=" || v !is String || v in cols || v.equals("latest", true) || c !in textCols || has(c, v)) return@map f
            val others = textCols.filter { it != c && has(it, v) }
            if (others.size == 1) Triple(others[0], op, v) else f
        })
    }

    /** Turns a plan into SQL. Column names come from the grammar, values are bound as parameters. */
    fun compile(p: Plan): Pair<String, List<Any?>> {
        val cols = p.table.columns.map { it.name }.toSet()
        val t = "\"${p.table.name}\""
        val args = mutableListOf<Any?>()
        val where = p.filters.map { (c, op, v) ->
            val col = "\"$c\""
            val rhs = when {
                v is String && v in cols && v != c -> "\"$v\""
                v is String && v.equals("latest", true) -> "(SELECT MAX($col) FROM $t)"
                v is String && v.equals("earliest", true) -> "(SELECT MIN($col) FROM $t)"
                else -> { args += if (op == "contains") "%$v%" else v; "?" }
            }
            if (op == "contains") "$col LIKE $rhs" else "$col $op $rhs"
        }
        val whereSql = if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")
        val isColumn = p.of in cols
        val value = when (p.calculate) {
            "count" -> if (isColumn) "COUNT(DISTINCT ${p.of})" else "COUNT(*)"
            "sum" -> "SUM(${p.of})"
            "average" -> "AVG(${p.of})"
            "max" -> "MAX(${p.of})"
            "min" -> "MIN(${p.of})"
            else -> null // list
        }
        val dir = when (p.order) { "highest" -> " DESC"; "lowest" -> " ASC"; else -> null }
        val lim = if (p.limit > 0) " LIMIT ${p.limit}" else ""
        val sql = when {
            value == null && p.groupBy != null ->
                "SELECT \"${p.groupBy}\", ${p.of} AS value FROM $t$whereSql" + (dir?.let { " ORDER BY value$it" } ?: "") + lim
            value == null -> "SELECT DISTINCT ${p.of} AS value FROM $t$whereSql ORDER BY value${dir ?: ""}$lim"
            p.groupBy != null -> "SELECT \"${p.groupBy}\", $value AS value FROM $t$whereSql GROUP BY \"${p.groupBy}\"" +
                " ORDER BY " + (dir?.let { "value$it" } ?: "\"${p.groupBy}\"") + lim
            else -> "SELECT $value AS value FROM $t$whereSql"
        }
        return sql to args
    }

    private fun card(docName: String, p: Plan, r: QueryResult, sql: String, args: List<Any?>): AnswerCard {
        val shownSql = args.fold(sql) { s, a -> s.replaceFirst("?", if (a is String) "'$a'" else Tables.fmt(a)) }
        val derived = Regex("[-+*/]").containsMatchIn(p.of)
        val how = buildString {
            if (p.assumption.isNotEmpty()) append("Assumption: ${p.assumption}\n")
            append("${p.calculate.replaceFirstChar { it.uppercase() }} of ${p.of} in ${p.table.sheet}")
            if (p.filters.isNotEmpty()) append(", where ") .append(p.filters.joinToString(" and ") { "${it.first} ${it.second} ${Tables.fmt(it.third)}" })
            p.groupBy?.let { append(", per $it") }
            append(".\nCalculated on your phone with: $shownSql")
        }
        if (r.rows.isNotEmpty() && r.rows.all { row -> row.last() == null })
            return AnswerCard(docName, Status.NOT_FOUND, "", howWorkedOut = how, missing = "No rows in the data match the question.")
        val name = when (p.calculate) { "count" -> "Count"; "sum" -> "Total"; "average" -> "Average"; "max" -> "Highest"; "min" -> "Lowest"; else -> "" }
        val answer = when {
            r.rows.isEmpty() -> "None. No rows in the data match."
            r.columns.size == 1 && p.calculate == "list" -> r.rows.joinToString(", ") { Tables.fmt(it[0]) }
            r.columns.size == 1 -> "$name ${p.of.replace('_', ' ')}: ${Tables.fmt(r.rows[0][0])}"
            else -> r.rows.take(30).joinToString("\n") { "${Tables.fmt(it[0])}: ${Tables.fmt(it[1])}" } +
                if (r.rows.size > 30) "\n… and ${r.rows.size - 30} more" else ""
        }
        // A formula the model chose (like profit = price - cost) is an interpretation, so it is labelled Inferred.
        return AnswerCard(docName, if (derived) Status.INFERRED else Status.FOUND, answer, howWorkedOut = how)
    }
}
