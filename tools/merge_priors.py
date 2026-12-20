#!/usr/bin/env python3
"""Патч 110: сливает опыт из отчётов Гидры (hydra-report-*.txt) в priors.json.

Использование:  python3 tools/merge_priors.py [--with-tg] priors.json отчёт1.txt отчёт2.txt ...
  --with-tg — брать посевы «…#tg» из отчётов (только для отчётов патча 110 и новее: там это входы, на которых проходил Telegram)
Делает две вещи:
  1) берёт блок «--- опыт сети (priors) ---» (то, что телефон накопил сам) и объединяет посевы и дата-центры;
  2) из строк отчёта собирает «адрес → дата-центр» по оператору (epcolo): какой вход у какого оператора куда ведёт.
Старые записи не затираются: посевы объединяются, дата-центр адреса берётся по большинству наблюдений.
Копию priors.json нужно положить и в app/src/main/assets/priors.json (скрипт делает это сам, если запущен из корня репозитория).
"""
import collections, json, os, re, shutil, sys

def load_block(text):
    i = text.find('--- опыт сети (priors) ---')
    if i < 0:
        return {}
    j = text.find('{', i)
    if j < 0:
        return {}
    depth = 0
    for k in range(j, len(text)):
        depth += (text[k] == '{') - (text[k] == '}')
        if depth == 0:
            try:
                return json.loads(text[j:k + 1])
            except Exception:
                return {}
    return {}

def net_of(text):
    m = re.search(r'Оператор сети: .*?\((\d+)\)', text)
    kind = re.search(r'Тип сети сейчас: (.*)', text)
    if m and kind and 'Мобильная' in kind.group(1):
        return 'cell:' + m.group(1)
    w = re.search(r'wifi:[0-9a-f]{6,}', text)
    if kind and 'Wi' in kind.group(1) and w:
        return w.group(0)
    return None

CONN_RE = re.compile(r'^(\d\d-\d\d \d\d:\d\d:\d\d)\.\d+\s+✔ подключено за [\d\.]+ с: wg/([\d\.]+:\d+)/\w+, дата-центр ([A-Z]{3})')
SWITCH_RE = re.compile(r'↻ сеть: (\S+) → (\S+)')

def mine_epcolo(text, final_net):
    """«адрес → дата-центр» с учётом того, в какой сети телефон был в момент подключения.

    В отчёте одна хронология охватывает несколько сетей (Wi-Fi, потом сотовая). Поэтому сеть отслеживается по строкам
    «↻ сеть: A → B»; до первой смены сеть — A, после последней — B. Строки без известной сети пропускаются.
    """
    lines = text.split('\n')
    switches = [(i, m.group(1), m.group(2)) for i, l in enumerate(lines) for m in [SWITCH_RE.search(l)] if m and '#tg' not in l]
    found = collections.defaultdict(collections.Counter)
    for i, l in enumerate(lines):
        m = CONN_RE.match(l)
        if not m:
            continue
        net = None
        before = [sw for sw in switches if sw[0] < i]
        if before:
            net = before[-1][2]
        elif switches:
            net = switches[0][1]
        else:
            net = final_net
        if net:
            found[net][(m.group(2), m.group(3))] += 1
    return found

def main(prior_path, reports, with_tg=False):
    pri = json.load(open(prior_path, encoding='utf-8'))
    votes = collections.defaultdict(collections.Counter)
    for r in reports:
        t = open(r, encoding='utf-8', errors='replace').read()
        for key, rec in load_block(t).items():
            if key.endswith('#tg') and not with_tg:
                continue  # до патча 110 в этих посевах были входы, на которых лишь подключился движок, а не прошёл Telegram
            cur = pri.setdefault(key, {'seeds': []})
            for s in rec.get('seeds', []):
                if s not in cur['seeds']:
                    cur['seeds'].append(s)
            if rec.get('colos') and not cur.get('colos'):
                cur['colos'] = rec['colos']
            for ep, colo in (rec.get('epcolo') or {}).items():
                votes[key][(ep, colo)] += 3
        for net, cnt in mine_epcolo(t, net_of(t)).items():
            for (ep, colo), n in cnt.items():
                votes[net][(ep, colo)] += n
    for key, c in votes.items():
        best = {}
        for (ep, colo), n in c.items():
            if ep not in best or n > best[ep][1]:
                best[ep] = (colo, n)
        cur = pri.setdefault(key, {'seeds': []})
        merged = dict(cur.get('epcolo') or {})
        merged.update({ep: colo for ep, (colo, n) in best.items()})
        cur['epcolo'] = dict(sorted(merged.items()))
    out = json.dumps(pri, indent=2, ensure_ascii=False) + '\n'
    open(prior_path, 'w', encoding='utf-8').write(out)
    asset = os.path.join('app', 'src', 'main', 'assets', 'priors.json')
    if os.path.isdir(os.path.dirname(asset)) and os.path.abspath(prior_path) != os.path.abspath(asset):
        shutil.copyfile(prior_path, asset)
    print('сетей в приорах:', len(pri), '; записей epcolo:', sum(len(v.get('epcolo', {})) for v in pri.values()))

if __name__ == '__main__':
    args = [a for a in sys.argv[1:] if a != '--with-tg']
    if len(args) < 2:
        sys.exit(__doc__)
    main(args[0], args[1:], with_tg='--with-tg' in sys.argv)
