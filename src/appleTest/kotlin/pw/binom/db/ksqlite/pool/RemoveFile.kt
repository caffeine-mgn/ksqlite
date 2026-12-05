package pw.binom.db.ksqlite.pool

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.remove

/**
 * Удаление файла для apple-таргетов.
 *
 * `expect fun removeFile` объявлен в `commonTest`: тест пула чистит каталог
 * временной базы между прогонами. На JVM и Linux реализация была, на apple —
 * нет, из-за чего `compileTestKotlinMacosArm64` падал с «expect declaration
 * has no actual declaration», и релиз с пулом не собирался вовсе.
 *
 * `platform.posix.remove` доступен во всех apple-таргетах, поэтому
 * реализация одна на `macosX64`, `macosArm64`, `iosArm64`,
 * `iosSimulatorArm64`.
 */
@OptIn(ExperimentalForeignApi::class)
actual fun removeFile(path: String) {
    remove(path)
}
