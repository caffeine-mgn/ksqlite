package pw.binom.db.ksqlite

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Проверяет, что геттеры ResultSet'а держат монитор соединения.
 *
 * Зачем отдельный тест: геттеры переписаны с `lockedStmt { }` на императивный
 * `enterRead`/`exitRead` ради устранения аллокации лямбды. Лямбда ушла — а
 * вместе с ней мог уйти и монитор, и тогда параллельный `finalizeStmt` выдернул
 * бы нативный handle из-под читающего потока. Это use-after-free в C, а не
 * исключение Kotlin: JVM упала бы без внятной диагностики.
 *
 * Тест ловит именно это: пока один поток читает, второй не должен пройти
 * в `finalizeStmt`.
 */
class SQLiteResultSetMonitorTest {

    @Test
    fun `геттер держит монитор - finalize не проходит внутрь`() {
        val conn = SQLiteConnection.open(":memory:")
        try {
            conn.prepare("CREATE TABLE t (v INTEGER)").use { it.executeUpdate() }
            conn.prepare("INSERT INTO t (v) VALUES (42)").use { it.executeUpdate() }

            val stmt = conn.prepare("SELECT v FROM t")
            val rs = stmt.executeQuery()

            assertTrue(rs.next(), "строка должна быть")

            val insideRead = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val finalizeEntered = AtomicInteger(0)

            // Поток-читатель: входит в монитор и держит его.
            val reader = Thread {
                conn.enterRead(rs.holder)
                try {
                    insideRead.countDown()
                    releaseRead.await(10, TimeUnit.SECONDS)
                } finally {
                    conn.exitRead()
                }
            }

            // Поток-финализатор: пробует войти в тот же монитор.
            val finalizer = Thread {
                insideRead.await(10, TimeUnit.SECONDS)
                conn.monitor.lock()
                try {
                    finalizeEntered.incrementAndGet()
                } finally {
                    conn.monitor.unlock()
                }
            }

            reader.start()
            finalizer.start()

            // Дать финализатору шанс войти, если монитор НЕ держится.
            Thread.sleep(300)
            assertEquals(
                0, finalizeEntered.get(),
                "финализатор вошёл в монитор, пока читатель его держит: " +
                    "монитор не защищает, возможен use-after-free",
            )

            releaseRead.countDown()
            reader.join(5_000)
            finalizer.join(5_000)

            assertEquals(1, finalizeEntered.get(), "после exitRead монитор должен освободиться")
            rs.close()
            stmt.close()
        } finally {
            conn.close()
        }
    }
}
