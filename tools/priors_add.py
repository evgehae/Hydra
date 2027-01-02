#!/usr/bin/env python3
"""Патч 169: добавляет в базу опыта входы из выгрузки 02.01, не затирая то, что накопил бот."""
import json

ADD = {
    "cell:25001": [
        "wg/8.6.112.0:2408/h3",
        "h3/2606:4700:103::1/g3",
        "h3/2606:4700:103::2/g3"
    ]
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
