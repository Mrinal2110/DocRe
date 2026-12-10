package docre.app.platform

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import docre.engine.Db
import docre.engine.DbFactory
import docre.engine.QueryResult

/** The engine's Db on top of Android's built-in SQLite. */
class AndroidDb(private val db: SQLiteDatabase) : Db {
    override fun exec(sql: String, args: List<Any?>) {
        db.compileStatement(sql).use { st ->
            args.forEachIndexed { i, a ->
                when (a) {
                    null -> st.bindNull(i + 1)
                    is Long -> st.bindLong(i + 1, a)
                    is Int -> st.bindLong(i + 1, a.toLong())
                    is Double -> st.bindDouble(i + 1, a)
                    is ByteArray -> st.bindBlob(i + 1, a)
                    else -> st.bindString(i + 1, a.toString())
                }
            }
            st.execute()
        }
    }

    override fun query(sql: String, args: List<Any?>): QueryResult =
        db.rawQuery(sql, args.map { it?.toString() }.toTypedArray()).use { c ->
            val rows = mutableListOf<List<Any?>>()
            while (c.moveToNext()) rows += (0 until c.columnCount).map { i ->
                when (c.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                    Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                    Cursor.FIELD_TYPE_BLOB -> c.getBlob(i)
                    else -> c.getString(i)
                }
            }
            QueryResult(c.columnNames.toList(), rows)
        }

    override fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try { val r = block(); db.setTransactionSuccessful(); return r } finally { db.endTransaction() }
    }

    override fun close() = db.close()

    companion object {
        val factory = DbFactory { path, readOnly ->
            AndroidDb(
                if (readOnly) SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
                else SQLiteDatabase.openOrCreateDatabase(path, null)
            )
        }
    }
}
