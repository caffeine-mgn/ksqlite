package pw.binom.db.ksqlite

import kotlin.concurrent.atomics.AtomicBoolean
import noalloc.NoAlloc
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual class SQLiteResultSet internal constructor(
    internal val holder: StmtHandle,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    /**
     * Чтение колонки под защитой времени жизни STATEMENT'а.
     *
     * Почему guard statement'а, а не соединения: `ps.close()` освобождает
     * `sqlite3_stmt`, и guard соединения такой `finalize` не задерживает.
     * Раньше здесь был `ReentrantLock` соединения — он задерживал, потому что
     * был один на всё. Теперь жизнь statement'а защищена отдельно.
     *
     * `@NoAlloc` невозможен: проверки бросают `SQLiteException`, а создание
     * исключения — аллокация. Плагин ловит это корректно, и это осознанный
     * компромисс: диагностика важнее обещания.
     */
    private inline fun <T> readOp(block: (Long) -> T): T {
        if (closed.load()) throw SQLiteException("ResultSet is closed")
        if (!holder.lifetime.enter()) throw SQLiteException("Statement is closing")
        try {
            if (holder.closed) throw SQLiteException("Statement is closed")
            return block(holder.stmt)
        } finally {
            holder.lifetime.exit()
        }
    }

    actual val columnCount: Int
        get() = readOp { SQLiteNative.columnCount(it) }

    actual fun next(): Boolean = readOp { stmt ->
        val rc = SQLiteNative.step(stmt)
        when (rc) {
            SQLiteNative.sqliteRow() -> true
            SQLiteNative.sqliteDone() -> false
            else -> throw mapError(holder.conn, rc, "next")
        }
    }

    actual fun columnName(index: Int): String = readOp { stmt ->
        SQLiteNative.columnName(stmt, index)
            ?: throw SQLiteException("columnName($index): null pointer")
    }

    actual fun columnType(index: Int): SqlType = readOp { stmt ->
        when (SQLiteNative.columnType(stmt, index)) {
            SQLiteNative.sqliteInteger() -> SqlType.INTEGER
            SQLiteNative.sqliteFloat() -> SqlType.REAL
            SQLiteNative.sqliteText() -> SqlType.TEXT
            SQLiteNative.sqliteBlob() -> SqlType.BLOB
            SQLiteNative.sqliteNull() -> SqlType.NULL
            else -> SqlType.NULL
        }
    }

    actual fun isNull(index: Int): Boolean = readOp { stmt ->
        SQLiteNative.columnType(stmt, index) == SQLiteNative.sqliteNull()
    }

    actual fun getLong(index: Int): Long? = readOp { stmt ->
        if (SQLiteNative.columnType(stmt, index) == SQLiteNative.sqliteNull()) {
            null
        } else {
            SQLiteNative.getLong(stmt, index)
        }
    }

    actual fun getInt(index: Int): Int? = readOp { stmt ->
        if (SQLiteNative.columnType(stmt, index) == SQLiteNative.sqliteNull()) {
            null
        } else {
            SQLiteNative.getLong(stmt, index).toInt()
        }
    }

    actual fun getDouble(index: Int): Double? = readOp { stmt ->
        if (SQLiteNative.columnType(stmt, index) == SQLiteNative.sqliteNull()) {
            null
        } else {
            SQLiteNative.getDouble(stmt, index)
        }
    }

    actual fun getText(index: Int): String? = readOp { stmt ->
        SQLiteNative.getText(stmt, index)
    }

    actual fun getBlob(index: Int): ByteArray? = readOp { stmt ->
        SQLiteNative.getBytes(stmt, index)
    }

    actual fun getVector(index: Int): FloatArray? {
        val bytes = getBlob(index) ?: return null
        // sqlite-vec stores float32 vectors as a raw BLOB: N * 4 bytes, no
        // header. ByteOrder.nativeOrder() — SQLite пишет в порядке платформы.
        if (bytes.size % 4 != 0) {
            throw SQLiteException("vector blob size ${bytes.size} is not a multiple of 4")
        }
        val floats = FloatArray(bytes.size / 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer().get(floats)
        return floats
    }

    actual fun getJson(index: Int): Json? = getText(index)?.let(::Json)

    actual fun getValue(index: Int): SqlValue {
        return when (val t = columnType(index)) {
            SqlType.NULL -> SqlValue.Null
            SqlType.INTEGER -> SqlValue.Integer(getLong(index)!!)
            SqlType.REAL -> SqlValue.Real(getDouble(index)!!)
            SqlType.TEXT -> SqlValue.Text(getText(index)!!)
            SqlType.BLOB -> SqlValue.Blob(getBlob(index)!!)
        }
    }

    actual override fun close() {
        if (closed.compareAndSet(false, true)) {
            // Сброс курсора: statement может быть переиспользован. Делается
            // под guard'ом statement'а — тот же, что у читателей.
            holder.conn.resetStmt(holder)
        }
    }
}

internal typealias SQLiteResultSetImpl = SQLiteResultSet
