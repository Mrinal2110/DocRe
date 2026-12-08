package docre.engine

import org.sqlite.SQLiteConfig
import java.sql.Connection

/** Test-only Db over sqlite-jdbc, mirroring the Android implementation. */
class JdbcDb(path: String, readOnly: Boolean) : Db {
    private val conn: Connection = SQLiteConfig().apply { setReadOnly(readOnly) }.createConnection("jdbc:sqlite:$path")

    override fun exec(sql: String, args: List<Any?>) {
        conn.prepareStatement(sql).use { st -> args.forEachIndexed { i, a -> st.setObject(i + 1, a) }; st.execute() }
    }

    override fun query(sql: String, args: List<Any?>): QueryResult = conn.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.executeQuery().use { rs ->
            val md = rs.metaData
            val cols = (1..md.columnCount).map { md.getColumnLabel(it) }
            val rows = mutableListOf<List<Any?>>()
            while (rs.next()) rows += (1..md.columnCount).map { i ->
                when (val v = rs.getObject(i)) { is Int -> v.toLong(); is Float -> v.toDouble(); else -> v }
            }
            QueryResult(cols, rows)
        }
    }

    override fun <T> transaction(block: () -> T): T {
        conn.autoCommit = false
        try { val r = block(); conn.commit(); return r } catch (e: Throwable) { conn.rollback(); throw e } finally { conn.autoCommit = true }
    }

    override fun close() = conn.close()
}

val jdbcFactory = DbFactory { path, ro -> JdbcDb(path, ro) }

/** Replies with canned JSON chosen by a matcher on the prompt. Records the prompts it saw. */
class FakeLlm(private val reply: (system: String, user: String) -> String) : Llm {
    val prompts = mutableListOf<String>()
    override fun complete(system: String, user: String, grammar: String?, maxTokens: Int): String {
        prompts += user
        return reply(system, user)
    }
}
