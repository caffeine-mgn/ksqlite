package pw.binom.db.ksqlite

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Проверяет [NativeGuard] на реальной гонке: читатели против закрытия.
 *
 * Зачем: guard заменил `ReentrantLock` в горячем пути геттеров. Ошибка в нём
 * не даёт исключения — она даёт SIGSEGV в нативном коде через неделю. Поэтому
 * проверяем не «компилируется», а инвариант: **пока читатель внутри, закрытие
 * не начинается; после начала закрытия новые читатели не входят**.
 */
class NativeGuardTest {

    @Test
    fun `закрытие не начинается пока читатель внутри`() {
        val guard = NativeGuard()
        assertTrue(guard.enter(), "первый вход должен пройти")

        val closed = AtomicInteger(0)
        val closer = Thread {
            if (guard.close()) closed.incrementAndGet()
        }
        closer.start()
        Thread.sleep(200)

        assertEquals(
            0, closed.get(),
            "закрытие прошло, пока читатель внутри: handle мог быть освобождён",
        )
        assertEquals(1, guard.activeCount())

        guard.exit()
        closer.join(5_000)
        assertEquals(1, closed.get(), "после exit закрытие должно пройти")
    }

    @Test
    fun `во время закрытия новые читатели не входят`() {
        val guard = NativeGuard()
        assertTrue(guard.enter())
        // Начинаем закрытие в отдельном потоке: он выставит closing и будет
        // ждать нашего выхода.
        val closer = Thread { guard.close() }
        closer.start()
        Thread.sleep(200)

        assertFalse(guard.enter(), "читатель вошёл в закрывающийся ресурс")

        guard.exit()
        closer.join(5_000)
        assertFalse(guard.enter(), "читатель вошёл после закрытия")
    }

    @Test
    fun `повторное закрытие не проходит`() {
        val guard = NativeGuard()
        assertTrue(guard.close(), "первое закрытие должно пройти")
        assertFalse(guard.close(), "второе закрытие не должно пройти")
    }

    @Test
    fun `много читателей параллельно - счётчик сходится в ноль`() {
        val guard = NativeGuard()
        val threads = 8
        val perThread = 20_000
        val start = CountDownLatch(1)
        val errors = AtomicInteger(0)

        val workers = (0 until threads).map {
            Thread {
                start.await(5, TimeUnit.SECONDS)
                repeat(perThread) {
                    if (!guard.enter()) {
                        errors.incrementAndGet()
                        return@repeat
                    }
                    guard.exit()
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(10_000) }

        assertEquals(0, errors.get(), "вход отказал при открытом ресурсе")
        assertEquals(0, guard.activeCount(), "счётчик читателей не сошёлся в ноль")
        assertTrue(guard.close(), "после всех читателей закрытие должно пройти")
    }
}
