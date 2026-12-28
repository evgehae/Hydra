#!/usr/bin/env python3
"""Патч 135: добавляет в базу опыта входы из отчётов 26.12, не затирая то, что накопил бот."""
import json

ADD = {
    "wifi:5aea6c54": ["wg/8.6.112.0:2408/h3"],
    "wifi:6b4a14ae": ["wg/8.6.112.3:2408/s3", "wg/8.6.112.1:2408/h3", "wg/8.6.112.1:2408/s3"],
    "wifi:116ea6ac": ["wg/162.159.192.140:2408/h3", "wg/162.159.192.4:2408/h3", "wg/162.159.192.3:2408/h3"],
    # из выгрузки опыта 28.12 (МТС)
    "cell:25001": ["wg/162.159.192.4:2408/h3", "wg/162.159.192.3:2408/h3", "wg/8.6.112.0:2408/h3",
                   "wg/162.159.192.6:2408/h3", "h3/2606:4700:103::1/g3", "h3/2606:4700:103::2/g3"],
}
for path in ("priors.json", "app/src/main/assets/priors.json"):
    with open(path, encoding="utf-8") as f:
        d = json.load(f)
    for net, seeds in ADD.items():
        cur = d.setdefault(net, {}).get("seeds") or []
        d[net]["seeds"] = cur + [s for s in seeds if s not in cur]
    with open(path, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print("обновлено:", path)
