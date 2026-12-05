package pw.binom.db.ksqlite.pool

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.remove

/**
 * Удаление файла для mingw (Windows).
 *
 * Тот же `expect fun removeFile` из `commonTest`. Windows-таргет участвует в
 * сборке, и без `actual` он падал так же, как apple-таргеты до этой правки.
 *
 * `platform.posix.remove` в mingw объявлен и работает через CRT.
 */
@OptIn(ExperimentalForeignApi::class)
actual fun removeFile(path: String) {
    remove(path)
}
