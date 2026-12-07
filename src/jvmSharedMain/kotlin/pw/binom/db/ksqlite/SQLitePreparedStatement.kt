package pw.binom.db.ksqlite

import java.nio.ByteBuffer
import java.nio.ByteOrder

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual class SQLitePreparedStatement internal constructor(
    internal val conn: SQLiteConnection,
    internal val sql: String,
) : AutoCloseable {

    /**
     * Общий handle со всеми result set'ами, которые из него вышли: закрытие
     * statement'а помечает его и больше не даёт нативным вызовам уйти на
     * освобождённый `sqlite3_stmt`.
     */
    private val handle: StmtHandle
    private val closed: Boolean
        get() = handle.closed

    init {
        handle = conn.locked {
            val stmtOut = LongArray(1)
            val rc = SQLiteNative.prepare(conn.handle, sql, stmtOut)
            if (rc != SQLiteNative.sqliteOk() || stmtOut[0] == 0L) {
                throw SQLiteException("prepare failed (code $rc): ${conn.errorMessage()} sql=$sql")
            }
            StmtHandle(stmtOut[0], conn)
        }
    }

    /*
     * Bind-методы и executeUpdate НЕ ходят через лямбду `op { }`.
     *
     * Причина: лямбда с захватом (`index`, `value`, `this`) — это объект в
     * куче на КАЖДЫЙ вызов. При вставке строки их шесть-семь на строку;
     * в цикле на миллион строк это миллион лишних объектов, каждый из которых
     * придётся собирать GC.
     *
     * Проверки те же, что были в `op`: соединение открыто, statement не
     * закрыт. Монитор берётся только вокруг нативного вызова.
     */

    private fun bindGuard(index: Int): Long {
        if (handle.closed) throw SQLiteException("Statement is closed")
        conn.checkOpen()
        if (index < 1) throw SQLiteException("bind index must be >= 1, got $index")
        return handle.stmt
    }

    actual fun bindNull(index: Int) {
        val stmt = bindGuard(index)
        runGuarded {
            bindCheck(stmt, SQLiteNative.bindNull(stmt, index), "bindNull", index)
        }
    }

    actual fun bindLong(index: Int, value: Long) {
        val stmt = bindGuard(index)
        runGuarded {
            bindCheck(stmt, SQLiteNative.bindLong(stmt, index, value), "bindLong", index)
        }
    }

    actual fun bindInt(index: Int, value: Int) {
        val stmt = bindGuard(index)
        runGuarded {
            bindCheck(stmt, SQLiteNative.bindLong(stmt, index, value.toLong()), "bindInt", index)
        }
    }

    actual fun bindDouble(index: Int, value: Double) {
        val stmt = bindGuard(index)
        runGuarded {
            bindCheck(stmt, SQLiteNative.bindDouble(stmt, index, value), "bindDouble", index)
        }
    }

    actual fun bindText(index: Int, value: String) {
        val stmt = bindGuard(index)
        runGuarded {
            bindCheck(stmt, SQLiteNative.bindText(stmt, index, value), "bindText", index)
        }
    }

    actual fun bindBlob(index: Int, value: ByteArray) {
        val stmt = bindGuard(index)
        runGuarded {
            bindCheck(stmt, SQLiteNative.bindBlob(stmt, index, value), "bindBlob", index)
        }
    }

    actual fun bindVector(index: Int, value: FloatArray) {
        // sqlite-vec accepts a raw float32 BLOB: N * 4 bytes, no header.
        val bytes = ByteArray(value.size * 4).also {
            ByteBuffer.wrap(it).order(ByteOrder.nativeOrder()).asFloatBuffer().put(value)
        }
        bindBlob(index, bytes)
    }

    actual fun clearBindings() {
        if (handle.closed) throw SQLiteException("Statement is closed")
        conn.checkOpen()
        val stmt = handle.stmt
        runGuarded {
            SQLiteNative.clearBindings(stmt)
        }
    }

    actual fun executeUpdate(): Int {
        if (handle.closed) throw SQLiteException("Statement is closed")
        conn.checkOpen()
        val stmt = handle.stmt

        val rc = conn.lockedStmt(handle) { SQLiteNative.step(it) }
        return when (rc) {
            SQLiteNative.sqliteDone(), SQLiteNative.sqliteOk() -> {
                conn.lockedStmt(handle) { SQLiteNative.reset(it) }
                conn.changes
            }
            else -> throw mapError(conn, rc, "executeUpdate")
        }
    }

    actual fun executeQuery(): SQLiteResultSet {
        if (handle.closed) throw SQLiteException("Statement is closed")
        conn.checkOpen()
        return SQLiteResultSetImpl(handle)
    }

    actual fun reset() {
        if (handle.closed) throw SQLiteException("Statement is closed")
        conn.checkOpen()
        val stmt = handle.stmt
        conn.lockedStmt(handle) { SQLiteNative.reset(it) }
    }

    actual override fun close() {
        conn.finalizeStmt(handle)
    }

    /**
     * Общая обёртка над statement'ом под монитором соединения.
     *
     * Оставлена для путей, где лямбда не в горячем такте (подготовка,
     * редкие операции). Горячие bind/step/reset идут напрямую — см.
     * комментарий выше.
     */
    private inline fun <T> op(block: (Long) -> T): T = conn.lockedStmt(handle) { block(it) }

    /**
     * Держит handle от освобождения на время нативного вызова.
     *
     * Лямбда inline, поэтому объекта в куче не создаёт: горячие bind/step
     * не платят за защиту.
     */
    private inline fun <T> runGuarded(block: () -> T): T {
        conn.checkOpen()
        if (!conn.guard.enter()) throw SQLiteException("Connection is closing")
        try {
            if (closed) throw SQLiteException("Statement is closed")
            return block()
        } finally {
            conn.guard.exit()
        }
    }

    private fun bindCheck(stmt: Long, rc: Int, op: String, index: Int) {
        if (rc != SQLiteNative.sqliteOk()) {
            throw SQLiteException("$op@$index failed (code $rc): ${conn.errorMessage()}")
        }
    }
}

internal typealias SQLitePreparedStatementImpl = SQLitePreparedStatement
