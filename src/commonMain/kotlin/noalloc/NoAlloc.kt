package noalloc

/**
 * Обещание компилятору: в теле этой функции нет ни одной аллокации в кучу под GC.
 *
 * Копия контракта из библиотеки `noalloc` (git.binom.pw/subochev/noalloc).
 * Объявлена здесь, а не подключена артефактом, по одной причине: артефакты
 * `noalloc-api`/`noalloc-plugin` в реестр не опубликованы, а CI ksqlite идёт
 * на GitHub-раннере, откуда внутренний Nexus недоступен. Проверку выполняет
 * плагин, который сопоставляет аннотацию по полному имени — поэтому копия с
 * тем же `package noalloc` и тем же именем работает.
 *
 * При появлении артефакта в реестре эту копию удалить и подключить
 * `compileOnly("pw.binom.noalloc:noalloc-api:<версия>")`.
 *
 * [AnnotationRetention.BINARY] — в рантайм не попадает, в бинарнике её нет.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
internal annotation class NoAlloc
