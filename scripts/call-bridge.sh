#!/usr/bin/env bash
#
# Запуск голосового моста для входящих звонков Telegram.
#
# Пока этот процесс слушает 127.0.0.1:19876, Raine поднимает трубку и говорит
# в реальном времени: слышит собеседника (распознавание речи), думает (LLM) и
# отвечает голосом (синтез). Без моста входящий звонок отклоняется сразу.
#
# Ключи и модели берутся из config.properties (voice_*, hearing_*, llm_*).
# Зависимости уже стоят в venv_calls; если его нет — создаётся сам.

set -euo pipefail

cd "$(dirname "$0")/.."

PYTHON="venv_calls/bin/python"

if [[ ! -x "$PYTHON" ]]; then
    echo "Создаю venv_calls и ставлю зависимости…"
    python3 -m venv venv_calls
    "$PYTHON" -m pip install --upgrade pip >/dev/null
    "$PYTHON" -m pip install ntgcalls numpy soundfile requests
fi

if ! "$PYTHON" -c "import ntgcalls, numpy, soundfile, requests" 2>/dev/null; then
    echo "В venv_calls не хватает зависимостей — ставлю."
    "$PYTHON" -m pip install ntgcalls numpy soundfile requests
fi

echo "Запускаю мост на 127.0.0.1:${CALL_BRIDGE_PORT:-19876}…"
# -u: без буферизации, иначе логи моста появляются с задержкой
exec "$PYTHON" -u call_bridge.py
