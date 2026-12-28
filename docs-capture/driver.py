"""Drives the IDE like a user: finds controls through the capture agent, then clicks and types with xdotool.

Positions are logical pixels (1600x1000); the display and the images have twice as many.
Command line: `driver.py ready` waits for the project window, `driver.py find REGEX` lists matching components.
"""

import json
import os
import re
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

SCALE = 2
WIDTH, HEIGHT = 1600, 1000
DISPLAY = os.environ.get("CAPTURE_DISPLAY", ":7")
PORT = os.environ.get("CAPTURE_PORT", "17654")
ENV = {**os.environ, "DISPLAY": DISPLAY}


def xdotool(*args) -> str:
    return subprocess.run(["xdotool", *map(str, args)], env=ENV, check=True, capture_output=True, text=True).stdout


class Item(dict):
    """A component on screen."""

    @property
    def center(self):
        x, y, width, height = self["bounds"]
        return x + width // 2, y + height // 2

    def labels(self):
        return [self[key] for key in ("name", "accessible", "text", "tooltip") if self[key]]


def ask_agent(path: str) -> list[Item]:
    # The agent is local, so the proxy settings of the environment do not apply.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(f"http://127.0.0.1:{PORT}/{path}", timeout=30) as response:
        return [Item(item) for item in json.load(response)]


def components() -> list[Item]:
    return ask_agent("components")


def text_places(text: str) -> list[Item]:
    """Where editors on screen show [text], in reading order of their components."""
    return ask_agent("text?" + urllib.parse.quote(text, safe=""))


def wait_text(text: str, index: int = 0, timeout: float = 30) -> Item:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        places = text_places(text)
        if len(places) > index:
            return places[index]
        time.sleep(0.4)
    raise TimeoutError(f"No editor on screen shows {text!r}")


def find_all(pattern: str, kind: str = "", exact: bool = True) -> list[Item]:
    """Components whose name, accessible name, text or tooltip matches [pattern], and whose class contains [kind]."""
    regex = re.compile(pattern)
    match = regex.fullmatch if exact else regex.search
    return [item for item in components() if kind in item["class"] and any(match(label) for label in item.labels())]


def find(pattern: str, kind: str = "", index: int = 0, exact: bool = True) -> Item | None:
    try:
        return find_all(pattern, kind, exact)[index]
    except IndexError:
        return None


def wait(pattern: str, kind: str = "", timeout: float = 60, index: int = 0, exact: bool = True) -> Item:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        item = find(pattern, kind, index, exact)
        if item:
            return item
        time.sleep(0.4)
    raise TimeoutError(f"Nothing on screen matches {pattern!r} ({kind or 'any class'})")


def wait_class(kind: str, timeout: float = 15) -> Item:
    """Waits for a component that has no label to find it by."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for item in components():
            if kind in item["class"]:
                return item
        time.sleep(0.3)
    raise TimeoutError(f"No {kind} on screen")


def wait_gone(pattern: str, kind: str = "", timeout: float = 180, exact: bool = False) -> None:
    deadline = time.monotonic() + timeout
    while find(pattern, kind, exact=exact):
        if time.monotonic() > deadline:
            raise TimeoutError(f"{pattern!r} is still on screen")
        time.sleep(0.5)


def move(x: float, y: float, seconds: float = 0) -> None:
    """Moves the pointer, along an eased path when [seconds] is set, so viewers can follow it."""
    target = (x * SCALE, y * SCALE)
    if seconds:
        shell = xdotool("getmouselocation", "--shell")
        start = [int(re.search(rf"{axis}=(\d+)", shell).group(1)) for axis in "XY"]
        steps = max(2, int(seconds * 40))
        begun = time.monotonic()
        for step in range(1, steps):
            t = step / steps
            eased = t * t * (3 - 2 * t)
            xdotool("mousemove", *(round(a + (b - a) * eased) for a, b in zip(start, target)))
            time.sleep(max(0.0, begun + seconds * t - time.monotonic()))
    xdotool("mousemove", round(target[0]), round(target[1]))
    time.sleep(0.12)


def click(target, button: int = 1, count: int = 1, seconds: float = 0) -> None:
    """Clicks an Item or an (x, y) position."""
    move(*(target.center if isinstance(target, Item) else target), seconds=seconds)
    xdotool("click", "--repeat", count, "--delay", 90, button)
    time.sleep(0.3)


def drag(start, end, button: int = 1, seconds: float = 0.8) -> None:
    move(*start)
    xdotool("mousedown", button)
    move(*end, seconds=seconds)
    xdotool("mouseup", button)
    time.sleep(0.3)


def scroll(position, notches: int, modifier: str = "", delay: float = 0.12) -> None:
    """Turns the wheel at [position]; positive [notches] scroll down."""
    move(*position)
    if modifier:
        xdotool("keydown", modifier)
    for _ in range(abs(notches)):
        xdotool("click", 5 if notches > 0 else 4)
        time.sleep(delay)
    if modifier:
        xdotool("keyup", modifier)


def key(*keys: str) -> None:
    for name in keys:
        xdotool("key", "--clearmodifiers", name)
        time.sleep(0.15)


def type_text(text: str, delay: int = 30) -> None:
    xdotool("type", "--delay", delay, text)
    time.sleep(0.2)


def screenshot(path: Path, box=None) -> Path:
    """Saves the screen, or the (x, y, width, height) [box] of it, at 2x."""
    path.parent.mkdir(parents=True, exist_ok=True)
    x, y, width, height = box or (0, 0, WIDTH, HEIGHT)
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "x11grab", "-draw_mouse", "0", "-video_size", f"{width * SCALE}x{height * SCALE}",
         "-i", f"{DISPLAY}+{x * SCALE},{y * SCALE}", "-frames:v", "1", str(path)],
        env=ENV, check=True,
    )
    return path


def settle(quiet: float = 1.2, timeout: float = 45) -> None:
    """Waits until the picture has not changed for [quiet] seconds, so views have loaded and animations have ended."""
    deadline = time.monotonic() + timeout
    last, since = None, time.monotonic()
    while time.monotonic() < deadline:
        # The status bar's progress is left out: background work there does not change the view.
        frame = subprocess.run(
            ["ffmpeg", "-v", "error", "-f", "x11grab", "-draw_mouse", "0", "-video_size", f"{WIDTH * SCALE}x{(HEIGHT - 32) * SCALE}",
             "-i", DISPLAY, "-frames:v", "1", "-vf", "scale=800:-1:flags=area,format=gray", "-f", "rawvideo", "-"],
            env=ENV, check=True, capture_output=True,
        ).stdout
        if frame != last:
            last, since = frame, time.monotonic()
        elif time.monotonic() - since >= quiet:
            return
        time.sleep(0.2)


def window_ready() -> None:
    """Waits for the project window and fills the screen with it."""
    deadline = time.monotonic() + 180
    while True:
        try:
            frame = next((item for item in components() if "IdeFrameImpl" in item["class"]), None)
            if frame and frame["window"]:
                break
        except OSError:
            pass
        if time.monotonic() > deadline:
            raise TimeoutError("The IDE did not open the project")
        time.sleep(1)
    window = xdotool("search", "--name", f"^{re.escape(frame['window'])}$").split()[-1]
    xdotool("windowmove", window, 0, 0, "windowsize", window, WIDTH * SCALE, HEIGHT * SCALE, "windowfocus", window)


if __name__ == "__main__":
    if sys.argv[1:] == ["ready"]:
        window_ready()
    elif len(sys.argv) == 3 and sys.argv[1] == "find":
        for found in components():
            if any(re.search(sys.argv[2], label) for label in found.labels()):
                print(found["bounds"], found["class"].rsplit(".", 1)[-1], found.labels())
    else:
        sys.exit(__doc__)
