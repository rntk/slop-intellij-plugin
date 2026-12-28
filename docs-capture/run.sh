#!/usr/bin/env bash
# The whole capture run: prepares the IDE and the plugin, takes every screenshot, records every screencast.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
export PYTHONDONTWRITEBYTECODE=1

./ide.sh stop
./setup.sh
trap './ide.sh stop' EXIT
./ide.sh start
result=0
python3 capture.py || result=1
python3 record.py || result=1
exit "$result"
