PATCH40 — YouTube на Wi-Fi: проба расходилась с реальным трафиком приложений
============================================================================
Поверх PATCH39. Go-ядро меняется (нужна сборка через Actions). Не компилировалось локально.

ЧТО ВИДНО В ОТЧЁТАХ 222412 / 224110
- На Wi-Fi все слоты дают «медиа YouTube: TLS 2–2.7 КБ» и «13 из 13», но YouTube-приложение «серое». На сотовой всё работает.
- Проба: TCP, маленький ClientHello вверх (~250 Б). YouTube: QUIC (UDP/443) и крупные пакеты. Дыру «вверх» по MTU и
  проблемы с UDP проба не видела.
- В отчёте 1 ключ сети «cell:25001» при активном Wi-Fi (src 192.168.0.113): сработала «ловушка Wi-Fi через мобильную» (cell_wifi, 12 ч)
  или канал был принудительно сотовым; туннель шёл по сотовой, пока телефон показывал Wi-Fi.

ЧТО СДЕЛАНО
Go:
  tlsprobe.go   ClientHello добивается padding до ~1200 Б: теперь проба проверяет и КРУПНЫЕ пакеты вверх
  appstats.go   (новый) пассивные счётчики трафика приложений: UDP/443 вверх/вниз, TCP SYN→SYN-ACK на 443;
                блок QUIC (ICMP «порт недоступен» → приложение сразу уходит на TCP), включается на лету
  engine.go     хуки в readTun (исходящие) и WritePacket (входящие)
  mobile/policy.go  SetBlockQuic, AppTrafficStats
Kotlin:
  HydraVpnService.kt  watchQuic: если приложения шлют >=25 пакетов UDP/443, а ответов <10% два окна подряд —
                      авто-блок QUIC для этой сети на 24 ч (журнал: QUIC_WATCH / QUIC_BLOCK); блок применяется
                      при старте ядра и при смене сети
  Prefs.kt            quicForce, quicBlockActive/addQuicBlock/clearQuicBlocks
  AdvancedScreens.kt  переключатель «Блокировать QUIC (UDP 443)» (после «Проверять YouTube»)

ТЕСТ (самый быстрый): на Wi-Fi Дополнительно → включить «Блокировать QUIC», закрыть и открыть YouTube.
  Заработало → причина в QUIC/UDP на пути Wi-Fi. Нет → пришли отчёт: в нём будут QUIC_WATCH и счётчики.

ФАЙЛЫ: appstats.go (НОВЫЙ); tlsprobe.go engine.go mobile/policy.go; app/src/main/java/app/hydra/{Prefs,HydraVpnService,AdvancedScreens}.kt
