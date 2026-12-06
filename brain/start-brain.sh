#!/usr/bin/env bash
# Start Narrato Brain on Linux or macOS.
set -e
cd "$(dirname "$0")"
PY=${PYTHON:-python3}
if [ ! -x .venv/bin/python ]; then
  echo "First run: setting things up (only once)..."
  "$PY" -m venv .venv
fi
if ! cmp -s requirements.txt .venv/installed.txt; then
  .venv/bin/python -m pip install --upgrade pip >/dev/null
  .venv/bin/python -m pip install -r requirements.txt
  cp requirements.txt .venv/installed.txt
fi
exec .venv/bin/python -m narrato_brain "$@"
