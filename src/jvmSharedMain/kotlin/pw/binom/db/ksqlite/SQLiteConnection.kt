package pw.binom.db.ksqlite

import java.util.concurrent.atomic.AtomicBoolean

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual class SQLiteConnection internal constructor(
    internal val handle: Long,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    /**
     * Защита времени жизни нативного handle — общая для ВСЕХ платформ
     * (`commonMain`), а не JVM-мьютекс.
     *
     * Раньше здесь стоял `ReentrantLock`: он защищал от `sqlite3_finalize`,
     * выполняющегося между `checkOpen()` и нативным вызовом (падения
     * SIGSEGV в `pthread_mutex_lock`). Но ReentrantLock есть только на JVM, а
     * такой же разрыв окна существует и в нативе — там защиты не было вовсе.
     *
     * [NativeGuard] закрывает окно счётчиком ссылок: читатели не блокируют
     * друг друга, закрытие ждёт их выхода. От гонки данных внутри SQLite
     * защищаться не нужно — библиотека собрана с `SQLITE_THREADSAFE=1`
     * (serialized, проверено `sqlite3_threadsafe()`), у неё свой мьютекс.
     */
    internal val guard = NativeGuard()

    init {
        require(handle != 0L) { "Tried to wrap a null SQLite handle" }
    }

    actual val isOpen: Boolean
        get() = !closed.get()

    /*
     * Три эти свойства читаются в цикле вставки (`executeUpdate` → `changes`),
     * поэтому лямбда `locked { }` здесь не используется: она даёт объект-
     * замыкание на каждое чтение. Монитор берётся вокруг одного нативного
     * вызова, проверка открытости — до него.
     */

    actual val lastInsertRowId: Long
        get() {
            checkOpen()
            return locked { SQLiteNative.lastInsertRowId(handle) }
        }

    actual val changes: Int
        get() {
            checkOpen()
            return locked { SQLiteNative.changes(handle) }
        }

    actual val totalChanges: Int
        get() {
            checkOpen()
            return locked { SQLiteNative.totalChanges(handle) }
        }

    actual fun prepare(sql: String): SQLitePreparedStatement =
        SQLitePreparedStatementImpl(this, sql)

    actual fun createStatement(): SQLiteStatement =
        SQLiteStatementImpl(this)

    actual fun exec(sql: String): Int = locked {
        val changesOut = IntArray(1)
        val rc = SQLiteNative.exec(handle, sql, changesOut)
        if (rc != SQLiteNative.sqliteOk()) {
            throw SQLiteException("exec failed (code $rc): ${lastErrorMessage()}")
        }
        changesOut[0]
    }

    actual fun beginTransaction() {
        execOrFail("BEGIN")
    }

    actual fun commit() {
        execOrFail("COMMIT")
    }

    actual fun rollback() {
        try {
            execOrFail("ROLLBACK")
        } catch (_: Throwable) {
            // rollback failures are non-fatal at this layer; the caller
            // is typically already unwinding from a primary exception.
        }
    }

    actual fun setBusyTimeout(millis: Int) {
        locked { SQLiteNative.busyTimeout(handle, millis) }
    }

    actual override fun close() {
        // guard.close() сам гарантирует единственного закрывающего: повторный
        // вызов вернёт false и НЕ станет освобождать handle второй раз.
        if (guard.close()) {
            closed.set(true)
            SQLiteNative.close(handle)
        }
    }

    /**
     * Выполняет [block], удерживая handle от освобождения.
     *
     * Лямбда здесь inline, поэтому объекта в куче не создаёт. Все нативные
     * вызовы обязаны идти через этот метод (или [guardedStmt]), иначе `close()`
     * из другого потока освободит handle прямо во время вызова.
     */
    internal inline fun <T> locked(block: () -> T): T {
        checkOpen()
        if (!guard.enter()) throw SQLiteException("Connection is closing")
        try {
            return block()
        } finally {
            guard.exit()
        }
    }

    /** Как [guarded], но дополнительно проверяет, что statement жив. */
    internal inline fun <T> lockedStmt(stmt: StmtHandle, block: (Long) -> T): T {
        checkOpen()
        if (!guard.enter()) throw SQLiteException("Connection is closing")
        try {
            if (!stmt.lifetime.enter()) throw SQLiteException("Statement is closing")
            try {
                if (stmt.closed) throw SQLiteException("Statement is closed")
                return block(stmt.stmt)
            } finally {
                stmt.lifetime.exit()
            }
        } finally {
            guard.exit()
        }
    }

    /**
     * Начать нативное чтение без лямбды в вызывающем коде.
     *
     * Зачем: лямбда с захватом (`index`, `this`) — объект в куче на КАЖДЫЙ
     * вызов геттера. В цикле `while (rs.next()) { rs.getLong(0) }` это лишний
     * объект на строку.
     *
     * Возвращает handle statement'а. Вызывающий ОБЯЗАН вызвать [exitRead]
     * в `finally`.
     */
    internal fun enterRead(stmt: StmtHandle): Long {
        checkOpen()
        if (!guard.enter()) throw SQLiteException("Connection is closing")
        if (!stmt.lifetime.enter()) {
            guard.exit()
            throw SQLiteException("Statement is closing")
        }
        if (stmt.closed) {
            stmt.lifetime.exit()
            guard.exit()
            throw SQLiteException("Statement is closed")
        }
        return stmt.stmt
    }

    /**
     * Снимает защиту, взятую [enterRead].
     *
     * Снимает ОБА уровня: guard соединения и lifetime statement'а. Раньше
     * снимался только guard — lifetime оставался занятым навсегда, и
     * `finalizeStmt` после первого чтения не проходил никогда (утечка handle).
     * Обязателен в `finally`.
     */
    internal fun exitRead(stmt: StmtHandle) {
        stmt.lifetime.exit()
        guard.exit()
    }

    /**
     * Закрывает statement (финализирует нативный handle).
     *
     * Ждёт, пока выйдут читатели ЭТОГО statement'а (`holder.lifetime`), и только
     * потом вызывает `sqlite3_finalize`. Без этого ожидания `rs.next()`,
     * выполняющийся в другом потоке, продолжил бы работу с освобождённым
     * `sqlite3_stmt` — SIGFPE внутри `sqlite3VdbeExec`.
     *
     * @return false, если statement уже был закрыт/финализирован.
     */
    internal fun finalizeStmt(stmt: StmtHandle): Boolean {
        // Дожидаемся читателей и становимся единственным закрывающим.
        if (!stmt.lifetime.close()) return false
        stmt.closed = true
        val handle = stmt.stmt
        if (handle != 0L) {
            SQLiteNative.finalize(handle)
        }
        return true
    }

    /** Сбрасывает курсор statement'а; после finalize — no-op. */
    internal fun resetStmt(stmt: StmtHandle) {
        if (closed.get()) return
        if (!stmt.lifetime.enter()) return
        try {
            if (stmt.closed) return
            SQLiteNative.reset(stmt.stmt)
        } finally {
            stmt.lifetime.exit()
        }
    }

    /** Проверка «открыто ли». Дёшево: чтение атомарного флага. */
    internal fun checkOpen() {
        if (closed.get()) throw SQLiteException("Connection is closed")
    }

    private fun execOrFail(sql: String) {
        locked {
            val changesOut = IntArray(1)
            val rc = SQLiteNative.exec(handle, sql, changesOut)
            if (rc != SQLiteNative.sqliteOk()) {
                throw SQLiteException("$sql failed (code $rc): ${lastErrorMessage()}")
            }
        }
    }

    private fun lastErrorMessage(): String {
        val buf = ByteArray(512)
        val n = SQLiteNative.errmsg(handle, buf, buf.size)
        if (n <= 0) return "unknown"
        return buf.copyOf(n).toString(Charsets.UTF_8)
    }

    actual companion object {
        actual fun open(path: String, readOnly: Boolean): SQLiteConnection {
            SQLiteNative.load()
            val flags = if (readOnly) {
                SQLiteNative.flagOpenReadOnly()
            } else {
                SQLiteNative.flagOpenReadWrite() or SQLiteNative.flagOpenCreate()
            }
            val handle = SQLiteNative.open(path, flags)
            if (handle == 0L) {
                throw SQLiteException("Can't open database '$path'")
            }
            return SQLiteConnection(handle)
        }

        actual fun memory(name: String?): SQLiteConnection {
            SQLiteNative.load()
            val flags = SQLiteNative.flagOpenReadWrite() or
                SQLiteNative.flagOpenCreate() or
                SQLiteNative.flagOpenMemory()
            val path = if (name.isNullOrBlank()) ":memory:" else "file:$name?mode=memory"
            val handle = SQLiteNative.open(path, flags)
            if (handle == 0L) {
                throw SQLiteException("Can't open in-memory database")
            }
            return SQLiteConnection(handle)
        }

        actual fun temporary(): SQLiteConnection = memory()
    }
}

internal typealias SQLiteConnectionImpl = SQLiteConnection
