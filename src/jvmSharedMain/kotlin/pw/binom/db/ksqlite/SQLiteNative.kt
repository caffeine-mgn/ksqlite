@file:OptIn(ExperimentalStdlibApi::class)

package pw.binom.db.ksqlite

import noalloc.NoAlloc

/**
 * JNI entry points for SQLite — every method here has a matching
 * Java_pw_binom_db_ksqlite_SQLiteNative_* implementation in
 * src/jvmMain/c/ksqlite_jni.c. Handles are raw sqlite3* / sqlite3_stmt*
 * pointers, opaque to the JVM side. Each call is one round-trip into
 * native code; the JNI layer is intentionally a thin pass-through with
 * no extra object lifetime tracking.
 *
 * Integer constants like the SQLITE_* flags and error codes are exposed
 * as static methods so the JVM callers can compose them without seeing
 * the SQLite header directly.
 */
internal object SQLiteNative {

    fun load() = loadNativeLibrary()

    @JvmStatic @NoAlloc external fun open(path: String, flags: Int): Long
    @JvmStatic @NoAlloc external fun close(handle: Long): Int

    @JvmStatic @NoAlloc external fun exec(handle: Long, sql: String, changesOut: IntArray?): Int

    @JvmStatic @NoAlloc external fun prepare(handle: Long, sql: String, stmtOut: LongArray?): Int
    @JvmStatic @NoAlloc external fun step(stmt: Long): Int
    @JvmStatic @NoAlloc external fun reset(stmt: Long): Int
    @JvmStatic @NoAlloc external fun finalize(stmt: Long): Int
    @JvmStatic @NoAlloc external fun clearBindings(stmt: Long): Int
    @JvmStatic @NoAlloc external fun busyTimeout(handle: Long, ms: Int): Int

    @JvmStatic @NoAlloc external fun lastInsertRowId(handle: Long): Long
    @JvmStatic @NoAlloc external fun changes(handle: Long): Int
    @JvmStatic @NoAlloc external fun totalChanges(handle: Long): Int

    @JvmStatic @NoAlloc external fun bindNull(stmt: Long, idx: Int): Int
    @JvmStatic @NoAlloc external fun bindLong(stmt: Long, idx: Int, value: Long): Int
    @JvmStatic @NoAlloc external fun bindDouble(stmt: Long, idx: Int, value: Double): Int
    @JvmStatic @NoAlloc external fun bindText(stmt: Long, idx: Int, value: String): Int
    @JvmStatic @NoAlloc external fun bindBlob(stmt: Long, idx: Int, value: ByteArray?): Int

    @JvmStatic @NoAlloc external fun columnCount(stmt: Long): Int
    @JvmStatic @NoAlloc external fun columnName(stmt: Long, idx: Int): String?
    @JvmStatic @NoAlloc external fun columnType(stmt: Long, idx: Int): Int
    @JvmStatic @NoAlloc external fun getLong(stmt: Long, idx: Int): Long
    @JvmStatic @NoAlloc external fun getDouble(stmt: Long, idx: Int): Double
    @JvmStatic @NoAlloc external fun getText(stmt: Long, idx: Int): String?
    @JvmStatic @NoAlloc external fun getBytes(stmt: Long, idx: Int): ByteArray?
    @JvmStatic @NoAlloc external fun errmsg(handle: Long, out: ByteArray, maxLen: Int): Int

    @JvmStatic @NoAlloc external fun flagOpenReadWrite(): Int
    @JvmStatic @NoAlloc external fun flagOpenCreate(): Int
    @JvmStatic @NoAlloc external fun flagOpenReadOnly(): Int
    @JvmStatic @NoAlloc external fun flagOpenMemory(): Int

    @JvmStatic @NoAlloc external fun sqliteOk(): Int
    @JvmStatic @NoAlloc external fun sqliteRow(): Int
    @JvmStatic @NoAlloc external fun sqliteDone(): Int
    @JvmStatic @NoAlloc external fun sqliteInteger(): Int
    @JvmStatic @NoAlloc external fun sqliteFloat(): Int
    @JvmStatic @NoAlloc external fun sqliteText(): Int
    @JvmStatic @NoAlloc external fun sqliteBlob(): Int
    @JvmStatic @NoAlloc external fun sqliteNull(): Int
}