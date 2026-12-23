#!/usr/bin/env python3
"""Склейка опыта устройств в priors.json (патч 112).

  python3 aggregate.py priors.json --fetch [--also app/src/main/assets/priors.json]
  python3 aggregate.py priors.json --input export.json

--fetch берёт отчёты у сборщика: GET $HYDRA_COLLECT_URL/v1/export?days=14 с заголовком Bearer $EXPORT_TOKEN.
Нет адреса или токена, сервер не ответил: пишет предупреждение и выходит с кодом 0 (сборку APK это ломать не должно).

Правила (защита от мусора и порчи общей базы):
  * один голос на устройство (берётся его последний отчёт);
  * принимаются только сети cell:<код оператора> и wifi:* (с суффиксом #tg для ветки TG-туннеля);
  * принимаются только входы формата стратегий Гидры и адреса из диапазонов Cloudflare;
  * вручную проверенные записи priors.json не удаляются и остаются впереди; новые входы идут после них,
    а вход с >= FRONT_VOTES голосами разных устройств ставится вперёд;
  * «адрес -> дата-центр» (epcolo) берётся по большинству голосов, при ничьей запись не меняется.
"""
import collections, datetime, json, os, re, shutil, sys, urllib.request

MIN_VOTES = int(os.environ.get('HYDRA_MIN_VOTES', '1'))      # сколько устройств должны подтвердить новый вход
FRONT_VOTES = int(os.environ.get('HYDRA_FRONT_VOTES', '3'))  # сколько устройств, чтобы поставить вход впереди проверенных
MAX_SEEDS = 40
MAX_EPCOLO = 500

NET_RE = re.compile(r'^(cell:\d{5,6}|wifi:\*)(#tg)?$')
SEED_RE = re.compile(r'^(wg|h3|masque|h2)/[A-Za-z0-9._:\-]+(/[A-Za-z0-9._:,@\-]+)*$')
EP_RE = re.compile(r'^[A-Za-z0-9.\-]+:\d{2,5}$')
COLO_RE = re.compile(r'^[A-Z]{3}$')
CF_PREFIXES = ('162.159.', '188.114.', '8.6.', '8.34.', '8.35.', '8.39.', '8.47.', '104.', '172.6', '172.7',
               '141.101.', '108.162.', '190.93.', '197.234.', '198.41.', '173.245.', '103.21.', '103.22.', '103.31.')


def host_ok(host):
    if host.endswith('cloudflareclient.com'):
        return True
    return re.fullmatch(r'\d{1,3}(\.\d{1,3}){3}', host) is not None and host.startswith(CF_PREFIXES)


def seed_ok(s):
    if not isinstance(s, str) or len(s) > 160 or not SEED_RE.match(s):
        return False
    host = s.split('/')[1].rsplit(':', 1)[0] if ':' in s.split('/')[1] else s.split('/')[1]
    return host_ok(host)


def ep_ok(ep):
    return isinstance(ep, str) and EP_RE.match(ep) is not None and host_ok(ep.rsplit(':', 1)[0])


def latest_per_device(reports):
    best = {}
    for r in reports:
        if not isinstance(r, dict) or not isinstance(r.get('id'), str):
            continue
        if r['id'] not in best or (r.get('ts') or 0) >= (best[r['id']].get('ts') or 0):
            best[r['id']] = r
    return list(best.values())


def merge(base, reports, min_votes=MIN_VOTES, front_votes=FRONT_VOTES):
    reports = latest_per_device(reports)
    seeds = collections.defaultdict(lambda: collections.defaultdict(set))
    colos = collections.defaultdict(lambda: collections.defaultdict(set))
    epc = collections.defaultdict(lambda: collections.defaultdict(lambda: collections.defaultdict(set)))
    for r in reports:
        dev = r['id']
        pri = r.get('priors')
        if not isinstance(pri, dict):
            continue
        for net, rec in pri.items():
            if not NET_RE.match(net) or not isinstance(rec, dict):
                continue
            for s in rec.get('seeds') or []:
                if seed_ok(s):
                    seeds[net][s].add(dev)
            for c in rec.get('colos') or []:
                if isinstance(c, str) and COLO_RE.match(c):
                    colos[net][c].add(dev)
            for ep, c in (rec.get('epcolo') or {}).items():
                if ep_ok(ep) and isinstance(c, str) and COLO_RE.match(c):
                    epc[net][ep][c].add(dev)
    out = json.loads(json.dumps(base))
    changed = 0
    for net in set(seeds) | set(colos) | set(epc):
        rec = out.setdefault(net, {})
        old = [s for s in rec.get('seeds', [])]
        new = sorted(((s, len(v)) for s, v in seeds[net].items() if len(v) >= min_votes and s not in old),
                     key=lambda x: (-x[1], x[0]))
        front = [s for s, n in new if n >= front_votes]
        rest = [s for s, n in new if n < front_votes]
        merged = (front + old + rest)[:MAX_SEEDS]
        if merged != old:
            changed += 1
        if merged or 'seeds' in rec:
            rec['seeds'] = merged
        if not rec.get('colos') and colos[net]:
            rec['colos'] = [c for c, _ in sorted(((c, len(v)) for c, v in colos[net].items()),
                                                  key=lambda x: (-x[1], x[0]))[:3]]
        if epc[net]:
            ep = rec.setdefault('epcolo', {})
            for addr, votes in epc[net].items():
                ranked = sorted(((c, len(v)) for c, v in votes.items()), key=lambda x: -x[1])
                if ranked[0][1] < min_votes or (len(ranked) > 1 and ranked[0][1] == ranked[1][1]):
                    continue
                if ep.get(addr) != ranked[0][0]:
                    ep[addr] = ranked[0][0]
                    changed += 1
            while len(ep) > MAX_EPCOLO:
                ep.pop(next(iter(ep)))
    return out, len(reports), changed


def fetch(days=14):
    base = os.environ.get('HYDRA_COLLECT_URL', '').strip().rstrip('/')
    token = os.environ.get('EXPORT_TOKEN', '').strip()
    if not base or not token:
        print('::notice::опыт устройств не подтянут: не заданы HYDRA_COLLECT_URL и EXPORT_TOKEN')
        return None
    req = urllib.request.Request(f'{base}/v1/export?days={days}', headers={'Authorization': 'Bearer ' + token, 'User-Agent': 'Hydra-CI'})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode('utf-8'))
    except Exception as e:  # сборка не должна падать из-за сборщика
        print(f'::warning::сборщик опыта недоступен: {e}')
        return None


def main(argv):
    args = [a for a in argv if not a.startswith('--')]
    if not args:
        print(__doc__)
        return 2
    path = args[0]
    also = argv[argv.index('--also') + 1] if '--also' in argv else None
    if '--input' in argv:
        reports = json.load(open(argv[argv.index('--input') + 1], encoding='utf-8'))
    elif '--fetch' in argv:
        reports = fetch()
        if reports is None:
            return 0
    else:
        print(__doc__)
        return 2
    try:
        base = json.load(open(path, encoding='utf-8'))
    except Exception:
        base = {}
    out, n, changed = merge(base, reports)
    text = json.dumps(out, ensure_ascii=False, indent=2) + '\n'
    old = open(path, encoding='utf-8').read() if os.path.exists(path) else ''
    if text != old:
        open(path, 'w', encoding='utf-8').write(text)
    if also:
        os.makedirs(os.path.dirname(also) or '.', exist_ok=True)
        shutil.copyfile(path, also)
    print(f'устройств: {n}, изменений: {changed}, сетей в базе: {len(out)}')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
