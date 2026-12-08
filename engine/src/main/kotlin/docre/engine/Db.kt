package docre.engine

/** Rows of Long / Double / String / null, plus the column names. */
data class QueryResult(val columns: List<String>, val rows: List<List<Any?>>)

/**
 * Minimal SQLite access, so the engine runs on Android (SQLiteDatabase) and in JVM tests (JDBC).
 */
interface Db {
    fun exec(sql: String, args: List<Any?> = emptyList())
    fun query(sql: String, args: List<Any?> = emptyList()): QueryResult
    fun <T> transaction(block: () -> T): T
    fun close()
}

/** Opens SQLite database files. [readOnly] connections are used to run model-written SQL safely. */
fun interface DbFactory {
    fun open(path: String, readOnly: Boolean): Db
}
