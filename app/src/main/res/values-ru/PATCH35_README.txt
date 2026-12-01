PATCH35 — живой пул WARP + авторежим + главный экран
=====================================================
Дата: 2026-12-01
База: PATCH34. Root не обязателен.

ЧТО СДЕЛАНО
-----------
1) Метрики пула больше не «вечные нули»
   После проверки сервисов (Telegram / YouTube) VpnService пишет
   результат в активный конфиг пула:
   - ✔ / ✘, successes / fails, colo, RTT, lastOk / lastCheck
   - specialWarpLastStatus = ok|fail

2) Авторежим
   - Интервал опроса пула (шкала 0…30 мин, по умолчанию 3)
   - maintainOnce: удаляет мёртвые (много fails, нет ok), дозаполняет до N
   - При строгом gate и падении TG/YT — failover на лучший резерв + soft heal

3) Главный экран
   Строка под colo/ping:
   ● Особое · WARP-1 · AmneziaWG · рабочий|не отвечает|ожидает проверки
   Цвет: зелёный / красный / жёлтый. Тап → экран особых подключений.

4) Экран «Особые подключения»
   - Живой список (обновление раз в 5 с)
   - Точки статуса у каждого конфига
   - Шкала размера пула + шкала интервала опроса
   - «Подробно»: id, тип, endpoint, colo, RTT, TG/YT, счётчики, даты
   - Удалить / Сделать активным

5) WarpPoolHolder — мост VpnService ↔ пул без DI

ФАЙЛЫ (заменить / добавить)
---------------------------
  app/src/main/java/app/hydra/Prefs.kt                 ЗАМЕНИТЬ
  app/src/main/java/app/hydra/HydraVpnService.kt        ЗАМЕНИТЬ
  app/src/main/java/app/hydra/MainActivity.kt           ЗАМЕНИТЬ
  app/src/main/java/app/hydra/HomeScreen.kt             ЗАМЕНИТЬ
  app/src/main/java/app/hydra/AdvancedScreens.kt        ЗАМЕНИТЬ (из 34)
  app/src/main/java/app/hydra/WarpPoolManager.kt         ЗАМЕНИТЬ
  app/src/main/java/app/hydra/SpecialWarpScreen.kt      ЗАМЕНИТЬ
  app/src/main/java/app/hydra/WarpPoolHolder.kt          НОВЫЙ
  app/src/main/res/values/strings.xml                   ЗАМЕНИТЬ (из 34)
  app/src/main/res/values-ru/strings.xml                ЗАМЕНИТЬ (из 34)
  PATCH35_README.txt

КАК ПРИМЕНИТЬ
-------------
1. Распакуй zip поверх клона Hydra
2. Не запускай bootstrap.sh
3. git add → commit → push → Actions → APK

КАК ПРОВЕРИТЬ
-------------
1. Xiaomi: фон + автозапуск + без ограничений батареи
2. Включи «Особые подключения»
3. Дождись подключения на главном экране
4. Открой YouTube и Telegram (или Диагностика → Проверить сервисы)
5. Вернись в пул: у активного должны появиться ✔ и successes > 0
6. На главном: зелёная точка и «рабочий»

ОГРАНИЧЕНИЕ (честно)
--------------------
Проверка TG/YT идёт по текущему туннелю (активный конфиг).
Резервы получают метрики после того, как станут активными
(failover или «Сделать активным»). Это осознанный компромисс:
не рвём пользователю интернет, гоняясь по 10 конфигам подряд.

Следующий шаг (ядро Go): разные endpoint/Amnezia-параметры
на каждый слот пула и тихий probe резерва без смены UI-туннеля.
