PATCH38 — YouTube media (googlevideo) + без авто-опроса всех
============================================================
Без root.

ЧТО СДЕЛАНО
-----------
1) «Медиа-check» на уровне ядра/сервиса (максимум без полного HTTP Range):
   - ServiceCheck: www.youtube.com + googlevideo + ytimg
   - Падение медиа-хостов = YouTube ✘ (в отчёте «Медиа YouTube»)
   - gate: при YouTubeGate один fail YouTube/медиа → смена пути (не ждём WhatsApp)

2) Во всей системе (особый + основной):
   - при включённом «Проверять YouTube» critical = ytDead (включая медиа)
   - TG/WA сами не обязаны ронять путь, если YT gate включён

3) Особый пул:
   - авто-опрос ВСЕХ резервов убран (интернет не мигает)
   - 1 fail YT → слот удаляется, берётся следующий
   - «Проверить все» остаётся только вручную

4) UI: пояснения про YouTube/медиа и ручной опрос

ФАЙЛЫ
-----
  app/src/main/java/app/hydra/HydraVpnService.kt
  app/src/main/java/app/hydra/WarpPoolManager.kt
  app/src/main/java/app/hydra/SpecialWarpScreen.kt
  app/src/main/java/app/hydra/HomeScreen.kt   (из 37, YT-статус)
  gate.go          (корень репо, рядом с brain.go)
  services.go      (корень репо)

Включи в Дополнительно: «Проверять YouTube после подключения».

ОГРАНИЧЕНИЕ
-----------
Проба — TCP SYN-ACK через туннель до youtube/googlevideo/ytimg, не HTTP Range
байт видео. Это сильнее «пинг сайта», но не 100% плеер. Полный Range потребует
расширения netstack в ядре.

КАК ПРИМЕНИТЬ
-------------
1. Замени 4 .kt и 2 .go
2. CI должен пересобрать Go-ядро (gomobile/AAR), иначе gate/services не попадут в APK
3. commit → push → Actions
