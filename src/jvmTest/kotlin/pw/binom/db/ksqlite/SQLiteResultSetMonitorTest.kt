package pw.binom.db.ksqlite

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Проверяет, что геттеры ResultSet'а держат защиту времени жизни STATEMENT'а.
 *
 * Зачем: `ps.close()` освобождает `sqlite3_stmt`. Если читатель в этот момент
 * внутри `rs.next()`, он продолжит работу с освобождённым handle — SIGFPE
 * внутри `sqlite3VdbeExec`, а не исключение Kotlin. Именно это падение
 * воспроизвёл `SQLiteJVMTest.concurrent close never crashes the JVM`, когда
 * защита была только на уровне соединения.
 *
 * Тест ловит регресс: пока читатель внутри, `finalizeStmt` обязан ждать, то есть
 * `sqlite3_finalize` не должен выполниться.
 */
class SQLiteResultSetMonitorTest {

    @Test
    fun `геттер держит statement - finalize не проходит внутрь`() {
        val conn = SQLiteConnection.open(":memory:")
        try {
            conn.prepare("CREATE TABLE t (v INTEGER)").use { it.executeUpdate() }
            conn.prepare("INSERT INTO t (v) VALUES (42)").use { it.executeUpdate() }

            val stmt = conn.prepare("SELECT v FROM t")
            val rs = stmt.executeQuery()

            assertTrue(rs.next(), "строка должна быть")

            val insideRead = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val finalizedWhileReading = AtomicInteger(0)

            // Читатель: взял handle и держит, как это делает геттер.
            val reader = Thread {
                conn.enterRead(rs.holder)
                try {
                    insideRead.countDown()
                    releaseRead.await(10, TimeUnit.SECONDS)
                } finally {
                    conn.exitRead(rs.holder)
                }
            }

            // Финализатор: пробует закрыть statement, пока читатель внутри.
            val finalizer = Thread {
                insideRead.await(10, TimeUnit.SECONDS)
                if (conn.finalizeStmt(rs.holder)) {
                    finalizedWhileReading.incrementAndGet()
                }
            }

            reader.start()
            finalizer.start()

            // Дать финализатору шанс закрыть, если защита не держится.
            Thread.sleep(300)
            assertEquals(
                0, finalizedWhileReading.get(),
                "statement финализирован, пока читатель держал handle: " +
                    "getLong() на освобождённом sqlite3_stmt = SIGFPE в нативе",
            )

            releaseRead.countDown()
            reader.join(10_000)
            // Финализатор ждал читателя и закрыл statement — но ровно один раз.
            // Повторный finalizeStmt обязан вернуть false (двойной free).
            finalizer.join(10_000)
            assertEquals(
                1, finalizedWhileReading.get(),
                "после выхода читателя finalize обязан пройти ровно один раз",
            )
            assertTrue(
                !conn.finalizeStmt(rs.holder),
                "повторный finalizeStmt не должен проходить: двойной free",
            )
        } finally {
            conn.close()
        }
    }
}
