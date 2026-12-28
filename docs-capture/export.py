"""Turns captured screenshots into the small WebP images of the documentation site.

`export.py DOCS_IMG [NAME...]` writes every screenshot, or only the named ones, to the site's image folder. The window frame
around the view is cut off, so the view's own text stays readable at the site's width. Needs Pillow.
"""

import os
import sys
from pathlib import Path

from PIL import Image

from driver import SCALE

OUT = Path(os.environ.get("CAPTURE_OUT") or Path(os.environ.get("CAPTURE_HOME", Path.home() / ".cache/insight-capture")) / "out")
# The editor area below its tabs, in logical pixels: left, top, right, bottom. It leaves out the focus border.
VIEW = (45, 89, 1555, 963)
WIDTH = 1600
# Right and bottom edges of the views that leave the rest of the page empty, as fractions of its width and height.
CROPS = {
    "diff-word-changes": (0.72, 0.8),
    "diff-diff-overview": (0.72, 1),
    "diff-word-constructs": (0.72, 0.8),
    "diff-metric-page-complexity": (0.72, 1),
    "diff-metric-page-trend": (0.72, 0.8),
    "code-word-page-words": (0.72, 0.8),
    "code-word-page-constructs": (0.72, 0.8),
    "report-viewer": (1, 0.5),
}
QUALITY = 78


def export(source: Path, target: Path) -> None:
    with Image.open(source) as image:
        view = image.convert("RGB").crop(tuple(edge * SCALE for edge in VIEW))
    # Every image keeps the same scale, so text has one size across the pages.
    scale = WIDTH / view.width
    right, bottom = CROPS.get(source.stem, (1, 1))
    view = view.crop((0, 0, round(view.width * right), round(view.height * bottom)))
    view.resize((round(view.width * scale), round(view.height * scale)), Image.Resampling.LANCZOS).save(target, "WEBP", quality=QUALITY, method=6)


def main(folder: str, names: list[str]) -> None:
    shots = OUT / "screenshots"
    total = 0
    for source in [shots / f"{name}.png" for name in names] or sorted(shots.glob("*.png")):
        target = Path(folder) / f"{source.stem}.webp"
        export(source, target)
        total += target.stat().st_size
        print(f"{target.stat().st_size / 1024:6.0f} KB  {target.name}")
    print(f"{total / 1024:6.0f} KB  in total")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2:])
