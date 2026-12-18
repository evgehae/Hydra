package app.hydra

/**
 * Патч 54: статус «все маршруты ведут в запрещённый дата-центр» узнаём по набору признаков, а не по одному символу.
 * После патчей 48/49 ядро пишет «🔄 …дата-центр…» вместо «⛔», из-за чего автопереход на мобильную сеть не срабатывал.
 */
/** Патч 55: сначала машинный код ядра (8-е поле статуса), текст — только запасной вариант для старого ядра. */
fun isBlockedColo(code: String, msg: String): Boolean = code == "blocked_colo" || isBlockedColoMsg(msg)

fun isBlockedColoMsg(msg: String): Boolean =
    msg.startsWith("⛔") ||
        ((msg.startsWith("🔄") || msg.startsWith("♻")) && (msg.contains("запрещённ") || msg.contains("дата-центр")))
