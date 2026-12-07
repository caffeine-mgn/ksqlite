package pw.binom.db.ksqlite

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Защита времени жизни нативного handle без мьютекса, общая для всех платформ.
 *
 * ## От чего защищает
 *
 * Не от гонки данных: SQLite собран с `SQLITE_THREADSAFE=1` (serialized), и
 * внутри у него свой мьютекс на соединение — одновременные вызовы
 * `sqlite3_column_int64` и `sqlite3_step` безопасны на уровне библиотеки
 * (проверено: `sqlite3_threadsafe()` возвращает 1).
 *
 * Защищает от **освобождения ресурса во время использования**. Между «взял
 * handle» и «вызвал нативную функцию» есть окно; если в этом окне другой поток
 * сделает `sqlite3_finalize`, вызов пойдёт по освобождённой памяти. Это не
 * исключение Kotlin, а SIGSEGV в C — ровно те падения, из-за которых в JVM
 * когда-то появился `synchronized(monitor)`.
 *
 * ## Почему не мьютекс
 *
 * `ReentrantLock` есть только на JVM. Мьютекс из `kotlinx.coroutines` —
 * `suspend`, а геттеры синхронные. Спин-лок на мьютексе в горячем цикле —
 * busy-wait.
 *
 * Здесь читатели не блокируют друг друга: вход — CAS-цикл, выход — один
 * декремент. Блокируется только закрытие, и оно редкое.
 *
 * ## Схема
 *
 * Два независимых атомика, потому что один не выражает «закрываюсь, но внутри
 * ещё N читателей»:
 *
 * ```
 * closing: AtomicBoolean   — началось закрытие (новые читатели не входят)
 * active:  AtomicInt       — сколько читателей внутри
 *
 * enter:   closing -> отказ
 *          active++ ; перепроверить closing -> если началось, откат и отказ
 * exit:    active--
 * close:   closing = true (CAS) ; ждать active == 0
 * ```
 *
 * Порядок в `enter` важен: сначала проверка, потом инкремент, потом ПОВТОРНАЯ
 * проверка. Без повторной читатель мог бы войти в момент, когда писатель уже
 * увидел `active == 0` и освободил handle.
 *
 * ## Почему закрытие ждёт бесконечно
 *
 * Читатель держит handle микросекунды: между `enter()` и `exit()` нет
 * блокирующих вызовов — только нативная функция. Поэтому ожидание исчерпается
 * за микросекунды даже при сотне читателей. Таймаут здесь был бы вреден: по
 * нему пришлось бы либо освободить handle при живых читателях (use-after-free),
 * либо не освободить вовсе (утечка дескриптора), и оба варианта хуже ожидания.
 *
 * Тест `NativeGuardStressTest` подтверждает: 200 читателей в раунде сходятся в
 * ноль быстро.
 *
 * ## Границы
 *
 * - Закрытие **не** lock-free: оно ждёт выхода читателей. Осознанно — закрытие
 *   одно на жизнь соединения, геттер вызывается миллионы раз.
 * - `@NoAlloc`-совместим: только операции над полями, без объектов.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class NativeGuard {

    private companion object {
        /**
         * Предел ожидания в [close]. Не для нормальной работы, а чтобы
         * обнаружить дефект: если читатель держит handle дольше десяти
         * секунд, значит `enter`/`exit` обёрнуты вокруг блокирующего вызова, и
         * это ошибка вызывающего кода, которую надо увидеть, а не пережить.
         */
        const val CLOSE_WAIT_MILLIS = 10_000L
    }

    private val closing = AtomicBoolean(false)
    private val active = AtomicInt(0)

    /**
     * Войти в критическую секцию.
     *
     * @return true — вход разрешён, [exit] обязателен; false — ресурс
     *   закрывается или закрыт, нативную функцию вызывать НЕЛЬЗЯ.
     */
    fun enter(): Boolean {
        // Ранний отказ: в закрывающийся ресурс не входят.
        if (closing.load()) return false
        active.addAndFetch(1)
        // Повторная проверка. Между первой проверкой и инкрементом писатель мог
        // выставить closing и увидеть active == 0 (нас там ещё не было),
        // освободить handle — и мы вошли бы в освобождённый ресурс.
        if (closing.load()) {
            active.addAndFetch(-1)
            return false
        }
        return true
    }

    /** Выход из критической секции. Обязателен после успешного [enter]. */
    fun exit() {
        active.addAndFetch(-1)
    }

    /**
     * Начать закрытие и дождаться выхода читателей.
     *
     * @return true — закрытие наше, handle можно освобождать; false — закрытие
     *   уже было начато другим потоком, освобождать НЕ нужно (это сделает он).
     */
    fun close(): Boolean {
        // Только один поток становится закрывающим. Остальные выходят сразу:
        // повторное освобождение handle — двойной free.
        if (!closing.compareAndSet(false, true)) return false

        // Ждём по времени, но не для «пережить», а чтобы поймать дефект
        // вызывающего кода: читатель обязан отпускать handle за микросекунды.
        val deadline = TimeSource.Monotonic.markNow() + CLOSE_WAIT_MILLIS.milliseconds
        var lastSeen = active.load()
        while (lastSeen > 0) {
            if (deadline.hasPassedNow()) {
                throw SQLiteException(
                    "close waited ${CLOSE_WAIT_MILLIS}ms, but $lastSeen reader(s) still hold " +
                        "the handle. Either close() races with real use, or enter()/exit() " +
                        "wrap a blocking call — both are caller bugs, not a slow reader.",
                )
            }
            lastSeen = active.load()
        }
        return true
    }

    /** Для тестов: сколько читателей внутри. */
    internal fun activeCount(): Int = active.load()
}
