# Music Player Desktop Widget

Local music player for NixOS + COSMIC + Wayland. Music is read from `~/Desktop/Music` and its subfolders.

## Run manually
```bash
nix develop
./run-widget.sh
```

## Keep running after IntelliJ closes
Run once from this project directory:
```bash
./install-user-service.sh
```
This installs and starts a systemd user service independent of IntelliJ's terminal.

Stop it:
```bash
./stop-widget.sh
```

View playback/startup diagnostics:
```bash
journalctl --user -u music-player-widget -f
```
