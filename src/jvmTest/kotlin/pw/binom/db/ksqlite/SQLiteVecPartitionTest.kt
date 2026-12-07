package pw.binom.db.ksqlite

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Регрессия: `vec0` с `PARTITION KEY` — то, на что опирается kgraph.
 *
 * Базовый тест `sqlite-vec auto-loaded vec0 table usable` проверяет vec0 без
 * партиции. kgraph связывает вектор с узлом через
 * `node_id TEXT PARTITION KEY`, и это отдельная возможность sqlite-vec:
 * без партиции `vec0` хранит только rowid, и связать вектор с узлом нечем.
 *
 * Проверяется три вещи, каждая ломается независимо:
 * 1. партиционированная таблица создаётся;
 * 2. KNN внутри одной партиции не отдаёт чужие партиции;
 * 3. `vec_distance_cosine` доступна как SQL-функция (нужна для пересчёта
 *    расстояния на стороне запроса).
 */
class SQLiteVecPartitionTest {
    private fun conn() = SQLiteConnection.memory()

    @Test
    fun `vec0 with partition key creates and isolates partitions`() {
        val c = conn()
        try {
            c.exec(
                """
                CREATE VIRTUAL TABLE node_vec USING vec0(
                  node_id TEXT PARTITION KEY,
                  embedding float[3]
                )
                """.trimIndent(),
            )

            val a1 = floatArrayOf(1.0f, 0.0f, 0.0f)
            val a2 = floatArrayOf(0.0f, 1.0f, 0.0f)
            val b1 = floatArrayOf(1.0f, 0.0f, 0.0f)

            fun insert(node: String, v: FloatArray) {
                c.prepare("INSERT INTO node_vec (node_id, embedding) VALUES (?, ?)").use { p ->
                    p.bindText(1, node)
                    p.bindVector(2, v)
                    p.executeUpdate()
                }
            }
            insert("a", a1)
            insert("a", a2)
            insert("b", b1)

            // KNN внутри партиции "a": ближайший — точная копия, второй — ортогональный.
            val q = floatArrayOf(1.0f, 0.0f, 0.0f)
            val found = mutableListOf<Pair<String, Double>>()
            c.prepare(
                """
                SELECT node_id, vec_distance_cosine(embedding, ?) AS d
                FROM node_vec
                WHERE node_id = ? AND embedding MATCH ? AND k = ?
                ORDER BY d ASC
                """.trimIndent(),
            ).use { p ->
                p.bindVector(1, q)
                p.bindText(2, "a")
                p.bindVector(3, q)
                p.bindLong(4, 2L)
                p.executeQuery().use { rs ->
                    while (rs.next()) {
                        val node = rs.getText(0)!!
                        val d = rs.getDouble(1)
                        assertNotNull(d, "расстояние не должно быть NULL")
                        found.add(node to d)
                    }
                }
            }

            assertEquals(2, found.size, "в партиции a ровно два вектора")
            assertTrue(found.all { it.first == "a" }, "чужая партиция протекла: $found")
            assertTrue(found[0].second < 0.001, "ближайший должен быть ~0, получено ${found[0].second}")
            assertTrue(found[1].second > 0.5, "ортогональный должен быть далеко, получено ${found[1].second}")
        } finally {
            c.close()
        }
    }

    @Test
    fun `vec_distance_cosine is available as sql function`() {
        val c = conn()
        try {
            c.prepare("SELECT vec_distance_cosine(?, ?) AS d").use { p ->
                p.bindVector(1, floatArrayOf(1.0f, 0.0f, 0.0f))
                p.bindVector(2, floatArrayOf(1.0f, 0.0f, 0.0f))
                p.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    val d = rs.getDouble(0)
                    assertNotNull(d)
                    assertTrue(d < 0.001, "одинаковые векторы → расстояние ~0, получено $d")
                }
            }
        } finally {
            c.close()
        }
    }

    @Test
    fun `vec0 rejects wrong dimension with clear message`() {
        val c = conn()
        try {
            c.exec(
                """
                CREATE VIRTUAL TABLE t USING vec0(embedding float[3])
                """.trimIndent(),
            )
            val err = runCatching {
                c.prepare("INSERT INTO t (rowid, embedding) VALUES (?, ?)").use { p ->
                    p.bindLong(1, 1L)
                    p.bindVector(2, floatArrayOf(1.0f, 2.0f)) // 2 вместо 3
                    p.executeUpdate()
                }
            }.exceptionOrNull()
            assertNotNull(err, "вставка вектора неверной длины должна падать")
            val msg = err.message ?: ""
            assertTrue(
                msg.contains("dimension", ignoreCase = true) || msg.contains("размер", ignoreCase = true),
                "сообщение должно упоминать размерность, получено: $msg",
            )
        } finally {
            c.close()
        }
    }
}
