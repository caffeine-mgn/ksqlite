package pw.binom.db.ksqlite

import kotlin.test.Test

/**
 * Замер аллокаций на пути чтения: геттер в цикле по строкам.
 *
 * Зачем: правка заменила `ReentrantLock` на [NativeGuard] с двумя CAS на
 * вход/выход. Надо доказать, что защита не добавила мусора в кучу — иначе
 * выигрыш от устранения лямбд съеден.
 *
 * Мерим `ThreadMXBean.getThreadAllocatedBytes`: это счётчик TLAB, он не
 * требует агента и не искажает картину.
 */
class ResultSetAllocBenchmark {

    @Test
    fun `замер чтения - 2000 строк x 5 колонок`() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean()
        if (bean !is com.sun.management.ThreadMXBean) {
            println("BENCH пропущен: getThreadAllocatedBytes недоступен")
            return
        }

        val conn = SQLiteConnection.open(":memory:")
        try {
            conn.exec("CREATE TABLE t (a INTEGER, b INTEGER, c INTEGER, d INTEGER, e INTEGER)")
            // 2000 строк одним INSERT ... SELECT из рекурсивного CTE.
            conn.exec(
                """
                WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 2000)
                INSERT INTO t SELECT n, n, n, n, n FROM seq
                """.trimIndent(),
            )

            val iterations = 20

            fun readAll(): Long {
                var acc = 0L
                conn.prepare("SELECT a, b, c, d, e FROM t").use { ps ->
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            acc += rs.getLong(0) ?: 0
                            acc += rs.getLong(1) ?: 0
                            acc += rs.getLong(2) ?: 0
                            acc += rs.getLong(3) ?: 0
                            acc += rs.getLong(4) ?: 0
                        }
                    }
                }
                return acc
            }

            // Прогрев: JIT, инициализация нативного слоя.
            readAll()
            readAll()

            val before = bean.getThreadAllocatedBytes(Thread.currentThread().id)
            var sink = 0L
            repeat(iterations) { sink += readAll() }
            val after = bean.getThreadAllocatedBytes(Thread.currentThread().id)

            val rows = 2000L * iterations
            val perRow = (after - before).toDouble() / rows
            println(
                "BENCH чтение: $iterations проходов x 2000 строк = $rows строк, " +
                    "%.3f байт/строка (sink=$sink)".format(perRow),
            )
        } finally {
            conn.close()
        }
    }
}
