#!/usr/bin/env bash
set -euo pipefail
systemctl --user disable --now music-player-widget.service
