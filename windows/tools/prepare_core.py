#!/usr/bin/env python3
"""Готовит общее ядро к сборке под Windows ТОЛЬКО в рабочей копии сборочного сервера (в репозиторий не коммитится).

Единственное место ядра, которое не собирается под Windows: setTTL в udprelay.go (на Windows другой тип дескриптора сокета).
Скрипт заменяет эту функцию заглушкой (TTL «шумовых» пакетов нужен только приёмам против DPI на Android) и убирает
ставший ненужным импорт syscall. Если ядро изменилось так, что скрипт не узнаёт функцию, он падает с понятным сообщением:
упадёт только сборка Windows, Android не затрагивается."""
import re, sys

path = 'udprelay.go'
s = open(path, encoding='utf-8').read()
m = re.search(r'func setTTL\(c \*net\.UDPConn, ttl int\) error \{.*?\n\}\n', s, re.S)
if not m:
    sys.exit('prepare_core: функция setTTL в udprelay.go не найдена или изменилась: поправь windows/tools/prepare_core.py')
s = s[:m.start()] + 'func setTTL(c *net.UDPConn, ttl int) error { return nil } // заглушка для Windows (prepare_core.py)\n' + s[m.end():]
if 'syscall.' not in s:
    s = s.replace('\t"syscall"\n', '')
open(path, 'w', encoding='utf-8').write(s)
print('prepare_core: setTTL заменён заглушкой, syscall в импортах:', '"syscall"' in s)
