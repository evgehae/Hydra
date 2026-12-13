#!/data/data/com.termux/files/usr/bin/sh
# Патч 86. Запускать в Termux при включённой Гидре (Termux должен быть в списке приложений split).
# Показывает, что реально отдают ретрансляторы Gemini и 4PDA и что видит Google/4PDA без ретранслятора.
# Результат целиком пришли Claude.
UA='Mozilla/5.0 (Linux; Android 15)'
t() { # имя  ip  хост  путь
  printf '\n== %s (%s -> %s%s)\n' "$1" "$2" "$3" "$4"
  if [ -n "$2" ]; then R="--resolve $3:443:$2"; else R=""; fi
  curl -sS -m 15 -A "$UA" $R -o /tmp/hy.body -D /tmp/hy.head -w 'код=%{http_code} ip=%{remote_ip} размер=%{size_download}\n' "https://$3$4" 2>&1
  head -n 1 /tmp/hy.head 2>/dev/null; grep -i '^location:' /tmp/hy.head 2>/dev/null | head -n 2
  grep -o -i -E 'unsupported[a-z_]*|not available in your (country|region)|недоступен в вашей стране|451|sorry' /tmp/hy.body 2>/dev/null | sort | uniq -c | head -n 5
}
echo "Какой IP видит внешний мир (выход туннеля):"; curl -sS -m 10 https://www.cloudflare.com/cdn-cgi/trace 2>&1 | grep -E '^(ip|loc|colo)='
t "Gemini напрямую через туннель"       ""               gemini.google.com /app
t "Gemini через ретранслятор 1"         45.155.204.190   gemini.google.com /app
t "Gemini через ретранслятор 2"         37.230.192.51    gemini.google.com /app
t "geminiweb-pa через ретранслятор 1"   45.155.204.190   geminiweb-pa.clients6.google.com /
t "assistant-s3-pa напрямую"            ""               assistant-s3-pa.googleapis.com /
t "4PDA напрямую через туннель"         ""               4pda.to /forum/index.php?showtopic=929115
t "4PDA через прокси 143.20.64.55"      143.20.64.55     4pda.to /forum/index.php?showtopic=929115
t "app.4pda.to:443 через прокси"        143.20.64.55     appbk.4pda.to /
echo; echo "Готово."
