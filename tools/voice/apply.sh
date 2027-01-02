#!/bin/sh
# Переключает Гидру на hydra-voice и пишет запись в CHANGELOG со следующим номером.
set -e
grep -q 'const vrHost = "hydra-collect' voicerelay.go || { echo "уже применено или voicerelay.go другой"; exit 1; }
sed -i 's/const vrHost = "hydra-collect/const vrHost = "hydra-voice/' voicerelay.go
N=$(( $(grep -m1 -o '^## Патч [0-9]*' CHANGELOG.md | grep -o '[0-9]*') + 1 ))
{ awk '/^## /{exit} {print}' CHANGELOG.md
  printf '## Патч %s — голос через Durable Object\n- tools/voice (отдельный Worker hydra-voice), voice-worker.yml, voicerelay.go (адрес). На телефоне не проверялся.\n\n' "$N"
  awk '/^## /{f=1} f' CHANGELOG.md; } > CHANGELOG.tmp && mv CHANGELOG.tmp CHANGELOG.md
echo "патч $N применён"
