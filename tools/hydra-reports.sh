#!/data/data/com.termux/files/usr/bin/bash
# Скачать отчёты пользователей за N дней (по умолчанию 3) в zip в «Загрузки».
read -rsp "EXPORT_TOKEN: " T; echo
d=$(mktemp -d)
code=$(curl -s -o "$d/reports.txt" -w '%{http_code}' -H "Authorization: Bearer $T" "https://hydra-collect.evgehae-cff.workers.dev/v1/reports?days=${1:-3}")
[ "$code" = 200 ] || { echo "Ошибка: код $code"; exit 1; }
python3 -c "import zipfile,sys;zipfile.ZipFile(sys.argv[2],'w',8).write(sys.argv[1],'reports.txt')" "$d/reports.txt" ~/storage/downloads/hydra-reports.zip \
  && echo "Отчётов: $(grep -c '^===== r:' "$d/reports.txt"). Файл: Загрузки/hydra-reports.zip" \
  && python3 -c "
import re,sys,datetime
t=sorted(int(x) for x in re.findall(r'^===== r:\S+:(\d{13}) =====',open(sys.argv[1],errors='replace').read(),re.M))
f=lambda x:datetime.datetime.fromtimestamp(x/1000).strftime('%d.%m %H:%M')
print('Самый старый:',f(t[0]),'· самый новый:',f(t[-1])) if t else None
" "$d/reports.txt"
rm -rf "$d"
