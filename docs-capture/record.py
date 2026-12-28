"""Records step-by-step screencasts of the plugin.

`record.py` records every cast; `record.py NAME...` records only those. Each becomes screencasts/NAME.mp4 (1600x1080, H.264)
in $CAPTURE_OUT, with the current step shown under the picture and clicks marked, and NAME.vtt with the same steps.
Start the IDE with ide.sh first.
"""

import re
import subprocess
import sys
import time

import capture
import driver as ide

FPS = 30
STRIP = 80
RING_SECONDS = 0.45


class Cast:
    """One recording: performs steps at a pace viewers can follow and remembers when each began."""

    def __init__(self, name: str):
        self.folder = capture.OUT / "screencasts"
        self.name = name
        self.raw = self.folder / f"{name}.raw.mkv"
        self.steps: list[tuple[float, str]] = []
        self.clicks: list[tuple[float, float, float]] = []

    def __enter__(self):
        self.folder.mkdir(parents=True, exist_ok=True)
        ide.move(800, 960)
        self.log = self.folder / f"{self.name}.log"
        with self.log.open("w") as log:
            self.recorder = subprocess.Popen(
                ["ffmpeg", "-nostats", "-y", "-f", "x11grab", "-draw_mouse", "1", "-framerate", str(FPS),
                 "-video_size", f"{ide.WIDTH * ide.SCALE}x{ide.HEIGHT * ide.SCALE}", "-i", ide.DISPLAY,
                 "-vf", f"scale={ide.WIDTH}:{ide.HEIGHT}:flags=area", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "10", str(self.raw)],
                stdin=subprocess.PIPE, stderr=log, env=ide.ENV,
            )
        # ffmpeg reports the clock time of the first frame, which the captions have to be measured from.
        while not (first := re.search(r"start: (\d+\.\d+)", self.log.read_text())):
            if self.recorder.poll() is not None:
                raise RuntimeError(f"ffmpeg could not record the display; see {self.log}")
            time.sleep(0.05)
        self.begun = float(first.group(1))
        time.sleep(0.5)
        return self

    def __exit__(self, kind, problem, trace):
        self.length = self.now()
        self.recorder.communicate(b"q")
        if kind is None:
            self.render()
        self.raw.unlink(missing_ok=True)
        self.log.unlink(missing_ok=True)

    def now(self) -> float:
        return time.time() - self.begun

    def step(self, text: str, read: float = 1.8) -> None:
        """Shows [text] from now on, and gives viewers [read] seconds before anything moves."""
        self.steps.append((self.now(), text))
        time.sleep(read)

    def click(self, target, after: float = 1.0) -> None:
        x, y = target.center if isinstance(target, ide.Item) else target
        ide.move(x, y, seconds=0.9)
        time.sleep(0.25)
        self.clicks.append((self.now(), x, y))
        ide.click((x, y))
        time.sleep(after)

    def spans(self):
        ends = [at for at, _ in self.steps[1:]] + [self.length]
        return [(at, end, text) for (at, text), end in zip(self.steps, ends)]

    def render(self) -> None:
        spans = self.spans()
        vtt = "WEBVTT\n\n" + "\n".join(f"{stamp(at)} --> {stamp(end)}\n{text}\n" for at, end, text in spans)
        (self.folder / f"{self.name}.vtt").write_text(vtt, encoding="utf-8")
        captions = self.folder / f"{self.name}.ass"
        captions.write_text(subtitles(spans, self.clicks), encoding="utf-8")
        subprocess.run(
            ["ffmpeg", "-v", "error", "-y", "-i", self.raw.name, "-vf",
             f"pad={ide.WIDTH}:{ide.HEIGHT + STRIP}:0:0:color=0x1E1F22,ass={captions.name}",
             "-c:v", "libx264", "-preset", "medium", "-crf", "20", "-pix_fmt", "yuv420p", "-movflags", "+faststart", f"{self.name}.mp4"],
            cwd=self.folder, check=True,
        )
        captions.unlink()
        print(f"  {self.name}.mp4, {self.length:.0f} s")


def stamp(seconds: float) -> str:
    minutes, rest = divmod(seconds, 60)
    return f"{int(minutes // 60):02}:{int(minutes % 60):02}:{rest:06.3f}"


def subtitles(spans, clicks) -> str:
    """The step captions under the picture and a growing ring at every click, as an ASS script."""
    def ass_time(seconds: float) -> str:
        return stamp(seconds)[1:-1]

    lines = [
        "[Script Info]", "ScriptType: v4.00+", f"PlayResX: {ide.WIDTH}", f"PlayResY: {ide.HEIGHT + STRIP}", "", "[V4+ Styles]",
        "Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, BackColour, Bold, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV",
        "Style: Step,Inter,30,&H00F0F0F0,&H00000000,&H00000000,0,1,0,0,4,32,32,0",
        "Style: Ring,Inter,10,&HFF000000,&H0032A8FF,&H00000000,0,1,4,0,5,0,0,0",
        "", "[Events]", "Format: Layer, Start, End, Style, Text",
    ]
    for number, (at, end, text) in enumerate(spans, start=1):
        place = rf"{{\pos(32,{ide.HEIGHT + STRIP // 2})}}"
        lines.append(f"Dialogue: 0,{ass_time(at)},{ass_time(end)},Step,{place}{{\\b1\\c&HFFA832&}}{number}{{\\b0\\c&HF0F0F0&}}   {text}")
    circle = "m 20 0 b 31 0 40 9 40 20 b 40 31 31 40 20 40 b 9 40 0 31 0 20 b 0 9 9 0 20 0"
    for at, x, y in clicks:
        motion = rf"\pos({x:.0f},{y:.0f})\fscx40\fscy40\t(\fscx150\fscy150\3a&HFF&)\p1"
        lines.append(f"Dialogue: 1,{ass_time(at)},{ass_time(at + RING_SECONDS)},Ring,{{{motion}}}{circle}")
    return "\n".join(lines) + "\n"


def canvas_session() -> None:
    capture.without_saved_canvas()
    with Cast("canvas-session") as cast:
        cast.step("Open any source file and find the Canvas Session action (Ctrl+Shift+A)", read=2.2)
        capture.open_canvas()
        cast.step("The file opens as a card. Underlined names link to their declarations", read=2.8)
        cast.step("Click a name to open its declaration as a new card, joined by an arrow")
        cast.click(ide.wait_text("CallGraphNode"), after=2.5)
        cast.step("The path at the top left leads back to any card on the way")
        cast.click(ide.wait("CallGraphAnalyzer.kt", "ActionLink"), after=1.5)
        cast.step("Open more declarations to branch out from the same file")
        cast.click(ide.wait_text("PsiLines"), after=2.5)
        cast.step("Zoom out to see the whole exploration. The session is saved as you go")
        for _ in range(5):
            cast.click(ide.wait("−", "JButton"), after=0.1)
        ide.move(1500, 900, seconds=0.8)
        time.sleep(3)


CASTS = {"canvas-session": canvas_session}


def main(names: list[str]) -> int:
    unknown = [name for name in names if name not in CASTS]
    if unknown:
        sys.exit(f"Unknown casts: {', '.join(unknown)}. Known: {', '.join(CASTS)}")
    capture.ready()
    for name in names or CASTS:
        print(name)
        CASTS[name]()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
