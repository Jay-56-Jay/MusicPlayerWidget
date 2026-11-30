#!/usr/bin/env python3
"""Local music player widget for COSMIC / Wayland using GTK4 Layer Shell."""

from ctypes import CDLL
from pathlib import Path
import json
import os
import subprocess
import sys
import threading

CDLL("libgtk4-layer-shell.so")
import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Gtk4LayerShell", "1.0")
from gi.repository import Gtk, GLib
from gi.repository import Gtk4LayerShell as LayerShell

ROOT = Path(__file__).resolve().parent.parent
MUSIC = Path(os.environ.get("MUSIC_WIDGET_DIRECTORY", str(Path.home() / "Desktop" / "Music"))).expanduser()
RIGHT = int(os.environ.get("MUSIC_WIDGET_MARGIN_RIGHT", "28"))
TOP = int(os.environ.get("MUSIC_WIDGET_MARGIN_TOP", "28"))
WIDTH = 370
BASE_HEIGHT = 184

CSS = """
.music-window {
    background: transparent;
}
.player-card {
    background: alpha(#171522, 0.97);
    color: #f5f2ff;
    border: 1px solid alpha(#b9a8e8, 0.23);
    border-radius: 17px;
    padding: 12px;
}
.track-title {
    font-size: 13px;
    font-weight: 700;
    color: #ffffff;
}
.track-artist {
    font-size: 11px;
    color: #aaa4bd;
}
.library-label {
    font-size: 9px;
    color: #aaa4bd;
}
.control-button {
    background: alpha(#ffffff, 0.08);
    color: #f5f2ff;
    border-radius: 10px;
    min-height: 30px;
    padding: 0 9px;
    font-size: 10px;
    font-weight: 600;
}
.control-button:hover {
    background: alpha(#b8a0f4, 0.25);
}
.play-button {
    background: #b69af4;
    color: #211a31;
    border-radius: 10px;
    min-height: 34px;
    padding: 0 13px;
    font-size: 11px;
    font-weight: 700;
}
.play-button:hover {
    background: #c9b5ff;
}
.progress trough {
    min-height: 4px;
    background: #393447;
    border-radius: 4px;
}
.progress highlight {
    background: #b69af4;
    border-radius: 4px;
}
.time-label {
    font-size: 9px;
    color: #aaa4bd;
}
.library-panel {
    background: alpha(#282438, 0.98);
    border: 1px solid alpha(#b9a8e8, 0.16);
    border-radius: 10px;
    padding: 7px;
}
.library-track {
    background: transparent;
    color: #f5f2ff;
    border-radius: 7px;
    padding: 6px 8px;
    min-height: 29px;
}
.library-track:hover {
    background: alpha(#b69af4, 0.22);
}
.library-empty {
    color: #aaa4bd;
    padding: 10px;
}
"""


def clock(value):
    value = max(0, int(value or 0))
    return f"{value // 60}:{value % 60:02d}"


class Window(Gtk.ApplicationWindow):
    def __init__(self, app):
        super().__init__(application=app)
        self.set_title("Music Player Widget")
        self.set_decorated(False)
        self.set_resizable(False)
        self.set_default_size(WIDTH, BASE_HEIGHT)
        self.set_size_request(WIDTH, -1)

        LayerShell.init_for_window(self)
        LayerShell.set_namespace(self, "music-player-widget")
        # BOTTOM is above the desktop background but below ordinary app windows.
        # BACKGROUND can place the surface underneath the desktop's own input surface.
        LayerShell.set_layer(self, LayerShell.Layer.BOTTOM)
        LayerShell.set_anchor(self, LayerShell.Edge.TOP, True)
        LayerShell.set_anchor(self, LayerShell.Edge.RIGHT, True)
        LayerShell.set_margin(self, LayerShell.Edge.TOP, TOP)
        LayerShell.set_margin(self, LayerShell.Edge.RIGHT, RIGHT)
        LayerShell.set_exclusive_zone(self, -1)
        LayerShell.set_keyboard_mode(self, LayerShell.KeyboardMode.NONE)

        self.library = []
        self.library_open = False
        self.backend = None
        self.backend_write_lock = threading.Lock()
        self.build_ui()
        self.start_backend()

    def build_ui(self):
        provider = Gtk.CssProvider()
        provider.load_from_data(CSS.encode("utf-8"))
        Gtk.StyleContext.add_provider_for_display(
            self.get_display(), provider, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION
        )

        self.card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=7)
        self.card.add_css_class("player-card")
        self.set_child(self.card)

        header = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=9)
        self.card.append(header)

        artwork = Gtk.Box()
        artwork.set_size_request(43, 43)
        artwork.set_halign(Gtk.Align.CENTER)
        artwork.set_valign(Gtk.Align.CENTER)
        artwork.add_css_class("play-button")
        music_note = Gtk.Label()
        music_note.set_markup('<span size="22000" weight="bold">♫</span>')
        artwork.append(music_note)
        header.append(artwork)

        information = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=3)
        information.set_hexpand(True)
        information.set_valign(Gtk.Align.CENTER)

        self.title = Gtk.Label(label="Choose a song", xalign=0)
        self.title.add_css_class("track-title")
        self.title.set_ellipsize(3)
        self.artist = Gtk.Label(label=str(MUSIC), xalign=0)
        self.artist.add_css_class("track-artist")
        self.artist.set_ellipsize(3)
        information.append(self.title)
        information.append(self.artist)
        header.append(information)

        self.library_button = self.make_button(
            "Library ▾", "Show or hide your music library", self.toggle_library
        )
        header.append(self.library_button)

        self.progress = Gtk.Scale.new_with_range(Gtk.Orientation.HORIZONTAL, 0, 100, 1)
        self.progress.add_css_class("progress")
        self.progress.set_draw_value(False)
        self.progress.set_hexpand(True)
        self.progress.connect("change-value", self.on_seek)
        self.card.append(self.progress)

        times = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL)
        self.elapsed = Gtk.Label(label="0:00")
        self.elapsed.add_css_class("time-label")
        self.remaining = Gtk.Label(label="0:00")
        self.remaining.add_css_class("time-label")
        times.append(self.elapsed)
        spacer = Gtk.Box()
        spacer.set_hexpand(True)
        times.append(spacer)
        times.append(self.remaining)
        self.card.append(times)

        controls = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=7)
        controls.set_halign(Gtk.Align.CENTER)
        self.card.append(controls)

        self.shuffle_button = self.make_button(
            "Shuffle", "Toggle shuffle", lambda *_: self.send("shuffle")
        )
        controls.append(self.shuffle_button)
        controls.append(self.make_button("Prev", "Previous track", lambda *_: self.send("previous")))
        self.play_button = self.make_button(
            "Play", "Play or pause", lambda *_: self.send("toggle"), "play-button"
        )
        controls.append(self.play_button)
        controls.append(self.make_button("Next", "Next track", lambda *_: self.send("next")))
        self.repeat_button = self.make_button(
            "Repeat", "Toggle repeat", lambda *_: self.send("repeat")
        )
        controls.append(self.repeat_button)

        self.status = Gtk.Label(label=f"Local music · {MUSIC}")
        self.status.add_css_class("library-label")
        self.status.set_ellipsize(3)
        self.status.set_xalign(0)
        self.card.append(self.status)

        # The library is part of the same layer-shell surface, not a popover.
        self.library_panel = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=5)
        self.library_panel.add_css_class("library-panel")
        self.library_panel.set_visible(False)

        self.library_heading = Gtk.Label(label="YOUR MUSIC", xalign=0)
        self.library_heading.add_css_class("library-label")
        self.library_panel.append(self.library_heading)

        self.library_scroll = Gtk.ScrolledWindow()
        self.library_scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        self.library_scroll.set_min_content_height(150)
        self.library_scroll.set_max_content_height(220)
        self.library_list = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
        self.library_scroll.set_child(self.library_list)
        self.library_panel.append(self.library_scroll)
        self.card.append(self.library_panel)

    @staticmethod
    def make_button(label, tooltip, callback, css_class="control-button"):
        button = Gtk.Button(label=label)
        button.add_css_class(css_class)
        button.set_tooltip_text(tooltip)
        button.set_focusable(False)
        button.connect("clicked", callback)
        return button

    def start_backend(self):
        try:
            self.backend = subprocess.Popen(
                ["java", "-cp", str(ROOT / "target" / "classes"), "Main", str(MUSIC)],
                cwd=ROOT,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=None,
                text=True,
                encoding="utf-8",
                bufsize=1,
            )
        except Exception as error:
            self.status.set_text(f"Java backend failed: {error}")
            return
        threading.Thread(target=self.read_backend, name="music-widget-reader", daemon=True).start()

    def read_backend(self):
        try:
            for line in self.backend.stdout:
                try:
                    message = json.loads(line)
                    GLib.idle_add(self.receive_backend_message, message)
                except (json.JSONDecodeError, TypeError):
                    continue
        except (OSError, ValueError):
            pass
        GLib.idle_add(self.backend_stopped)

    def backend_stopped(self):
        if self.backend is not None and self.backend.poll() is not None:
            self.status.set_text(f"Music backend stopped (exit {self.backend.returncode})")
        return GLib.SOURCE_REMOVE

    def send(self, command, **values):
        if self.backend is None or self.backend.poll() is not None:
            self.status.set_text("Music backend is not running")
            return
        message = json.dumps({"command": command, **values}, ensure_ascii=False)
        try:
            with self.backend_write_lock:
                self.backend.stdin.write(message + "\n")
                self.backend.stdin.flush()
        except (BrokenPipeError, OSError, ValueError) as error:
            self.status.set_text(f"Backend communication failed: {error}")

    def receive_backend_message(self, message):
        message_type = message.get("type")
        if message_type == "library":
            self.library = message.get("tracks", [])
            count = len(self.library)
            self.library_heading.set_text(f"YOUR MUSIC · {count} TRACK{'S' if count != 1 else ''}")
            self.populate_library()
            self.status.set_text(f"{count} song{'s' if count != 1 else ''} · Desktop/Music")
        elif message_type == "state":
            self.title.set_text(message.get("title", "Choose a song"))
            self.artist.set_text(message.get("artist", "Local music"))
            self.play_button.set_label("Pause" if message.get("playing") else "Play")

            duration = float(message.get("duration") or 0)
            position = float(message.get("position") or 0)
            self.progress.handler_block_by_func(self.on_seek)
            self.progress.set_range(0, max(1, duration))
            self.progress.set_value(min(position, duration) if duration else 0)
            self.progress.handler_unblock_by_func(self.on_seek)
            self.elapsed.set_text(clock(position))
            self.remaining.set_text(clock(duration))

            shuffle_enabled = bool(message.get("shuffle"))
            repeat_enabled = bool(message.get("repeat"))
            self.shuffle_button.set_label("Shuffle ✓" if shuffle_enabled else "Shuffle")
            self.repeat_button.set_label("Repeat ✓" if repeat_enabled else "Repeat")
            self.shuffle_button.set_opacity(1.0 if shuffle_enabled else 0.65)
            self.repeat_button.set_opacity(1.0 if repeat_enabled else 0.65)
        elif message_type == "error":
            self.status.set_text(message.get("message", "Playback error"))
        elif message_type == "diagnostic":
            self.status.set_text(message.get("message", "MPV diagnostic")[:100])
        return GLib.SOURCE_REMOVE

    def populate_library(self):
        child = self.library_list.get_first_child()
        while child is not None:
            next_child = child.get_next_sibling()
            self.library_list.remove(child)
            child = next_child

        if not self.library:
            empty = Gtk.Label(label=f"No audio files found in {MUSIC}", wrap=True, xalign=0)
            empty.add_css_class("library-empty")
            self.library_list.append(empty)
            return

        for track in self.library:
            title = track.get("title", "Untitled track")
            relative_path = track.get("path", title)
            button = Gtk.Button(label=title)
            button.add_css_class("library-track")
            button.set_halign(Gtk.Align.FILL)
            button.set_tooltip_text(relative_path)
            button.set_focusable(False)
            button.connect("clicked", self.select_track, int(track.get("index", -1)))
            self.library_list.append(button)

    def select_track(self, _button, index):
        if index >= 0:
            self.send("select", index=index)
            self.set_library_open(False)

    def toggle_library(self, *_):
        self.set_library_open(not self.library_open)
        if self.library_open:
            self.send("rescan")

    def set_library_open(self, is_open):
        self.library_open = is_open
        self.library_panel.set_visible(is_open)
        self.library_button.set_label("Library ▴" if is_open else "Library ▾")
        # Force GTK to recalculate the layer-shell surface after expanding/collapsing.
        self.card.queue_resize()
        self.queue_resize()

    def on_seek(self, _scale, _scroll_type, value):
        self.send("seek", value=value)
        return False

    def close_backend(self):
        if self.backend is not None and self.backend.poll() is None:
            self.send("quit")
            try:
                self.backend.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self.backend.terminate()
                try:
                    self.backend.wait(timeout=1)
                except subprocess.TimeoutExpired:
                    self.backend.kill()


class App(Gtk.Application):
    def __init__(self):
        super().__init__(application_id="ie.skynet.jay13.MusicPlayerWidget")
        self.window = None

    def do_activate(self):
        if self.window is None:
            self.window = Window(self)
        self.window.present()

    def do_shutdown(self):
        if self.window is not None:
            self.window.close_backend()
        Gtk.Application.do_shutdown(self)


def main():
    if os.environ.get("XDG_SESSION_TYPE") == "x11":
        print("This widget requires a Wayland session with GTK4 Layer Shell.", file=sys.stderr)
    if not LayerShell.is_supported():
        print("GTK Layer Shell is unavailable on this compositor/session.", file=sys.stderr)
        return 2
    return App().run(sys.argv)


if __name__ == "__main__":
    raise SystemExit(main())
