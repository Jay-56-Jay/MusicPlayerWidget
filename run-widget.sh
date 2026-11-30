#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p "$HOME/Desktop/Music"
mvn -q -DskipTests package
exec python3 -u widget/desktop_widget.py
