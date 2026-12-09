# Music Player Desktop Widget

Local music player for NixOS + COSMIC + Wayland.
Also works on Hyprland, and Caelestia. 
Music is read from `~/Desktop/Music` and its subfolders.

## Run manually
Download the code from here, and unzip it in a directory of your choosing. 
CD into the directory you chose, and run the following. 
```bash
nix develop
./run-widget.sh
./install-user-service.sh
```
This installs and starts a systemd user service independent of your terminal.
A folder should appear on your desktop to put your music in. 
Put the MP3 files for the songs of your choosing into this folder. 

Stop it:
```bash
./stop-widget.sh
```

View playback/startup diagnostics:
```bash
journalctl --user -u music-player-widget -f
```
