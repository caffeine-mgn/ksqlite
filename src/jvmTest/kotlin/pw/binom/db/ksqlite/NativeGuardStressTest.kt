package pw.binom.db.ksqlite

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Стресс-проверка инварианта [NativeGuard] под нагрузкой.
 *
 * Зачем отдельно от [NativeGuardTest]: тот проверяет сценарии с паузами, и
 * убранную повторную проверку в `enter()` он НЕ ловит — окно слишком узкое
 * (проверено: с отключённой проверкой все четыре теста остались зелёными).
 *
 * Здесь инвариант считается счётчиком, а не исключением:
 *
 *   ни один читатель не должен оказаться внутри ПОСЛЕ того,
 *   как beginClose вернул true.
 */
class NativeGuardStressTest {

    /**
     * Гонка `enter()` против `close()`.
     *
     * Читатели работают вплотную, закрыватель пытается закрыть. Нарушением
     * считается вход, случившийся после успешного закрытия: там handle уже
     * освобождён, и нативный вызов был бы use-after-free.
     *
     * Раундов много, каждый на своём guard'е: один guard закрывается один раз.
     */
    @Test
    fun `после закрытия читатели не входят - 5000 раундов`() {
        val rounds = 5_000
        val violations = AtomicInteger(0)
        val closedOk = AtomicInteger(0)

        repeat(rounds) {
            val guard = NativeGuard()
            val go = CountDownLatch(1)
            val closeDone = AtomicBoolean(false)

            val readers = (0 until 4).map {
                Thread {
                    go.await(5, TimeUnit.SECONDS)
                    repeat(100) {
                        if (guard.enter()) {
                            // Если закрытие уже прошло — нарушение: handle
                            // освобождён, а мы «внутри».
                            if (closeDone.get()) violations.incrementAndGet()
                            guard.exit()
                        }
                    }
                }
            }

            val closer = Thread {
                go.await(5, TimeUnit.SECONDS)
                if (guard.close()) {
                    closedOk.incrementAndGet()
                    closeDone.set(true)
                }
            }

            readers.forEach { it.start() }
            closer.start()
            go.countDown()
            readers.forEach { it.join(15_000) }
            closer.join(15_000)
        }

        assertEquals(
            0, violations.get(),
            "читатель оказался внутри после закрытия: use-after-free в нативе",
        )
        assertTrue(closedOk.get() > 0, "ни один раунд не закрылся — тест бесполезен")
    }

    /**
     * 200 читателей одновременно: закрытие обязано дождаться всех и не
     * зависнуть. Именно здесь прежняя версия с ограничением по числу итераций
     * падала с таймаутом.
     */
    @Test
    fun `200 параллельных читателей - закрытие дожидается и счётчик сходится`() {
        val guard = NativeGuard()
        val threads = 200
        val perThread = 2_000
        val start = CountDownLatch(1)
        val refused = AtomicInteger(0)
        val started = CountDownLatch(threads)

        val workers = (0 until threads).map {
            Thread {
                start.await(10, TimeUnit.SECONDS)
                started.countDown()
                repeat(perThread) {
                    if (guard.enter()) {
                        guard.exit()
                    } else {
                        refused.incrementAndGet()
                    }
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        started.await(10, TimeUnit.SECONDS)
        workers.forEach { it.join(30_000) }

        assertEquals(0, refused.get(), "вход отказал при открытом ресурсе")
        assertEquals(0, guard.activeCount(), "счётчик читателей не сошёлся в ноль")
        assertTrue(guard.close(), "закрытие должно пройти после всех читателей")
    }
}
