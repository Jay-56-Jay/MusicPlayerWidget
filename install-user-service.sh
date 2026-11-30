#!/usr/bin/env bash
set -euo pipefail
PROJECT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
NIX_BIN="$(command -v nix || true)"
if [[ -z "$NIX_BIN" ]]; then
  echo "Nix was not found on PATH." >&2
  exit 1
fi
mkdir -p "$HOME/.config/systemd/user"
cat > "$HOME/.config/systemd/user/music-player-widget.service" <<EOF
[Unit]
Description=Music Player Desktop Widget
After=graphical-session.target
PartOf=graphical-session.target

[Service]
Type=simple
WorkingDirectory=$PROJECT_DIR
ExecStart=$NIX_BIN develop $PROJECT_DIR --command $PROJECT_DIR/run-widget.sh
Restart=on-failure
RestartSec=3
KillMode=control-group
Environment=PYTHONUNBUFFERED=1

[Install]
WantedBy=default.target
EOF
systemctl --user daemon-reload
systemctl --user enable --now music-player-widget.service
echo "Installed and started. It will run independently of IntelliJ."
echo "Logs: journalctl --user -u music-player-widget -f"
echo "Stop: systemctl --user stop music-player-widget"
