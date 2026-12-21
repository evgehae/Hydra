# Сборщик опыта Гидры

Устройства раз в сутки отправляют обезличенный опыт (коды операторов, ID стратегий, дата-центры), сборщик хранит его,
а GitHub Actions забирает и вливает в `priors.json`: раз в сутки (`experience.yml`) и при каждой сборке APK (`build.yml`).
Приложение берёт свежий `priors.json` из репозитория, а новая сборка уже содержит его внутри.

    телефоны ──POST /v1/submit──▶ Cloudflare Worker (KV) ◀──GET /v1/export── GitHub Actions ──▶ priors.json ──▶ APK и устройства

## Развёртывание (один раз, около 10 минут, без консоли)

1. Cloudflare → Workers & Pages → KV → Create namespace `hydra-collect`.
2. Workers & Pages → Create → Worker, имя ровно `hydra-collect` (тогда адрес `https://hydra-collect.evgehae-cff.workers.dev`
   совпадает с адресом по умолчанию в приложении) → Deploy → Edit code → вставить весь `worker.js` → Deploy.
3. Worker → Settings → Bindings → Add → KV namespace: переменная `HYDRA_KV`, namespace `hydra-collect`.
4. Worker → Settings → Variables and Secrets → Add → тип Secret, имя `EXPORT_TOKEN`, значение: длинный случайный пароль.
5. GitHub → репозиторий → Settings → Secrets and variables → Actions:
   * вкладка Secrets: `EXPORT_TOKEN` с тем же паролем;
   * вкладка Variables: `HYDRA_COLLECT_URL` = `https://hydra-collect.evgehae-cff.workers.dev` (без `/v1/...`).
6. Проверка: в приложении «Дополнительно» → «Делиться опытом» выключить и включить (появится сообщение «Опыт отправлен, спасибо!»),
   затем GitHub → Actions → experience → Run workflow. В журнале будет «устройств: N, изменений: M».

Если у воркера другое имя или адрес, поменяй `DEFAULT_URL` в `Telemetry.kt` или создай воркер с именем `hydra-collect`.

## Что хранится и что делает склейка

* Воркер хранит отчёт устройства один раз в сутки, 120 дней, без IP отправителя. В отчёте: версия приложения и Android, производитель,
  несколько настроек туннеля, `priors` (сети `cell:<код оператора>` и `wifi:*`, ID стратегий, дата-центры), результаты DNS-проб ИИ.
* `aggregate.py`: один голос на устройство; принимаются только сети и входы формата Гидры и адреса Cloudflare; проверенные вручную записи
  `priors.json` не удаляются и остаются впереди; вход, подтверждённый тремя устройствами (`HYDRA_FRONT_VOTES`), ставится вперёд;
  «адрес → дата-центр» по большинству голосов. Порог для нового входа: `HYDRA_MIN_VOTES` (по умолчанию 1).
* Нет адреса, токена или сборщик не ответил: склейка пропускается, сборка APK не ломается.

## Ручной запуск

    export HYDRA_COLLECT_URL=https://hydra-collect.evgehae-cff.workers.dev EXPORT_TOKEN=пароль
    python3 tools/collector/aggregate.py priors.json --fetch --also app/src/main/assets/priors.json
    # или из файла: curl -H "Authorization: Bearer $EXPORT_TOKEN" "$HYDRA_COLLECT_URL/v1/export?days=14" > export.json
    python3 tools/collector/aggregate.py priors.json --input export.json
