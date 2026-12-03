PATCH43 — итог аудита проекта (поверх PATCH42). Только Kotlin. Не компилировалось.
1) УДАЛИТЬ из репозитория app/src/main/java/app/hydra/Telemetry.kt: патч 28 велел убрать сбор статистики, файл остался
   мёртвым кодом (на него никто не ссылается, адрес-заглушка hydra-collect.example.workers.dev). Zip удалять файлы не умеет.
2) WarpPoolManager.restart: уровень перезапуска «full» вместо «soft». Ручной выбор конфига (full, TUN пересоздаётся) лечил «нет трафика»,
   а переключение слотов менеджером шло soft и оставляло прежний TUN.
3) HydraVpnService: подтверждённый сбой слота → performHeal("full") вместо "soft" (то же самое).
4) HydraVpnService.startVpn: в первые 3 минуты после загрузки ждём, пока Android проверит сеть (VALIDATED), до 60 с (журнал: «после загрузки сеть ещё не проверена»).
Файлы: app/src/main/java/app/hydra/WarpPoolManager.kt, HydraVpnService.kt
