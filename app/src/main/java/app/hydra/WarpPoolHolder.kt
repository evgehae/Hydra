package app.hydra

/** Доступ к пулу из VpnService и колбэк перезапуска VPN. */
object WarpPoolHolder {
    @Volatile var manager: WarpPoolManager? = null

    /** Вызывается пулом, когда нужно переподключить туннель (probe / failover). */
    @Volatile var restartVpn: ((String) -> Unit)? = null
}
