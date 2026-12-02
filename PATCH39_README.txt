PATCH39 — настоящий media-check + настоящий пул «Особых подключений»
=====================================================================
База: PATCH38. Go-ядро МЕНЯЕТСЯ (нужен gomobile bind через Actions). Не компилировалось локально.

ЧТО БЫЛО НЕ ТАК (по коду и отчёту 105022)
1) Пул был витриной. В ядре 3 файла аккаунтов; registerReport() при существующем файле
   возвращает «уже есть», поэтому «Создать ещё» ничего не создавала. При выборе WARP-2/3/4/5 ядро
   каждый раз поднимало одну и ту же wg/8.47.69.0:2408/q3 на аккаунте №1. Метрики писались в «активный»
   слот, хотя туннель был тот же. Отсюда красные точки без удаления и без новых конфигов.
2) Менеджер пула жил в Activity: при закрытом приложении метрики и замена слотов не работали.
3) Парсер ytDead: (содержит «✘» И «googlevideo») срабатывал на любой ✘ при живом googlevideo.
4) Один сбой DNS одного хоста → сразу удаление слота + двойной перезапуск (soft и hard в одну секунду);
   проверка шла через 13 с после рестарта.
5) «Media-check» = DNS + SYN до одного IP. SYN-ACK ✔ при серых роликах (MTU, умерший поток, SNI-фильтр).

ЧТО СДЕЛАНО
Go:
  tlsprobe.go (новый)  TLS ClientHello с SNI googlevideo/ytimg через туннель; успех = ответ сервера >= 1400 Б
                       (больше одного сегмента: проверяет и данные, и крупные пакеты). Диагностика: RST / тишина / обрыв.
  engine.go            attemptDev.tlsp + перехват пакетов пробы в WritePacket
  services.go          ServiceCheck: медиа-хосты проверяются TLS, «✔ ... TLS N Б за M мс»
  gate.go              YouTube в serviceGate = mediaPathOK(googlevideo | ytimg): действует и на ОСНОВНОМ подключении
  mobile/slot.go (нов) SetPoolSlot, RegisterSlotReport, SlotAccountID, ExportSlotConfig, DeleteSlot, slotMatch
  mobile/vpn_usque.go  слот подменяет аккаунт и фильтрует стратегии по «вкусу»
Kotlin:
  WarpPoolManager.kt   слот = свой аккаунт WARP + вкус (amnezia=wg:j4, amnezia_quic=wg:q3,q3r,h3, amnezia_stun=wg:s3,
                       wireguard=wg:*, masque_h3=h3:*, masque_h2=h2:*). Подтверждённый сбой YouTube → слот и аккаунт
                       удаляются, активным становится лучший, фоном создаётся НОВЫЙ слот (тип по статистике сети). Бесконечно.
                       Слоты патчей 33–38 (без аккаунта) при первом проходе удаляются и создаются заново.
  WarpPoolHolder.kt    процессный синглтон
  HydraVpnService.kt   парсер по строкам; YouTube мёртв = оба медиа-хоста ✘ (или www + любой медиа);
                       два провала подряд (перепроверка через 8 с); прогрев 10 с после старта не учитывается;
                       deadDns >= 2 имён, deadBase = Google И Cloudflare; один перезапуск вместо двух;
                       setPoolSlot перед стартом ядра
  Prefs.kt             ytGate по умолчанию ВКЛ везде; specialWarpTypeStats; тип amnezia_stun
  AccountController.kt registerSlotBlocking
  MainActivity.kt      берёт менеджер из WarpPoolHolder

ФАЙЛЫ (пути от корня репозитория)
  tlsprobe.go НОВЫЙ; engine.go services.go gate.go ЗАМЕНИТЬ
  mobile/slot.go НОВЫЙ; mobile/vpn_usque.go ЗАМЕНИТЬ
  app/src/main/java/app/hydra/: WarpPoolManager.kt WarpPoolHolder.kt HydraVpnService.kt Prefs.kt
                                AccountController.kt MainActivity.kt  ЗАМЕНИТЬ

КАК ПРИМЕНИТЬ: распаковать поверх клона, bootstrap.sh НЕ запускать, commit+push, дождаться зелёного Actions.

КАК ПРОВЕРИТЬ
1. Особые подключения: старые слоты исчезнут, появятся новые (по одному раз в ~6 с, возможен лимит Cloudflare).
2. «Подробно»: у каждого слота свой PrivateKey/Address.
3. В журнале: «слот xxxx (wg:q3,q3r,h3): стратегий N», «медиа YouTube: ... TLS N Б», YT_CHECK 1/2, SPECIAL_POOL.
4. Диагностика → Проверить сервисы: у «Медиа YouTube» должно быть «TLS N Б».

ОГРАНИЧЕНИЯ / РИСКИ
- Резервы по-прежнему проверяются только когда активны (один туннель на процесс).
- Если на Cloudflare сработает лимит регистраций, пул наполнится за несколько проходов.
- Если TLS-проба даст ложный ✘ на здоровом пути, пришли отчёт: порог tlsProbeWant в tlsprobe.go.
