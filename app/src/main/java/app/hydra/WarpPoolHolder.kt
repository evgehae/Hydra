package app.hydra

/** Доступ к пулу из VpnService без DI. */
object WarpPoolHolder {
    @Volatile var manager: WarpPoolManager? = null
}
