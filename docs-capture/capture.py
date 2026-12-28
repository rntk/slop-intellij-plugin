"""Captures the documentation screenshots of the views that need no LLM or Decisions API.

`capture.py` runs every scene in order; `capture.py NAME...` runs only those. Images go to $CAPTURE_OUT, by default
$CAPTURE_HOME/out, with captions in manifest.json. Start the IDE with ide.sh first.
"""

import json
import os
import re
import sys
import time
import traceback
from pathlib import Path

import driver as ide

OUT = Path(os.environ.get("CAPTURE_OUT") or Path(os.environ.get("CAPTURE_HOME", Path.home() / ".cache/insight-capture")) / "out")
BASE = os.environ.get("CAPTURE_BASE", "HEAD~1")
# Commits that moved code out of WallView.kt into new files.
MOVES_BASE, MOVES_TARGET = "cbe5d3e~1", "becabf2"
# Every file touched in the range is counted at every commit, so commits that touch hundreds of files take minutes.
TREND_RANGE = "HEAD~4..HEAD"
CODE_FOLDER = "src/main/kotlin/dev/insight/callgraph"
# The radar draws a spoke for each file, so it takes a folder with fewer of them.
RADAR_FOLDER = "src/main/kotlin/dev/insight/llm"
REPORT = "flows/callgraph.md"
SYMBOL = "callgraph/CallGraphAnalyzer.kt:41:12"

shots: list[dict] = []


def shoot(name: str, caption: str, park=(1590, 960)) -> None:
    """Saves the settled screen. The pointer is parked first, as hover highlights and tooltips would show; None leaves it."""
    if park:
        ide.move(*park)
    ide.settle()
    ide.screenshot(OUT / "screenshots" / f"{name}.png")
    shots.append({"file": f"screenshots/{name}.png", "caption": caption})
    print(f"  {name}")


def close_tabs() -> None:
    """Closes every editor tab, so a scene does not depend on the ones before it."""
    while label := ide.find(r"Close\. .*", "ActionButton"):
        ide.click(label)
        time.sleep(0.3)


def search_everywhere(shortcut: str, text: str) -> None:
    """Accepts the first result for [text]. Results arrive late, and Enter does nothing before them, so it is repeated."""
    ide.key(shortcut)
    ide.wait_class("SeTextField")
    # The popup drops what is typed while it is still opening.
    time.sleep(1)
    ide.type_text(text, delay=12)
    for _ in range(8):
        time.sleep(1.5)
        ide.key("Return")
        # Pressed again only once the popup has surely stayed open, or the key would reach the editor.
        for _ in range(8):
            time.sleep(0.4)
            if not any("SeTextField" in item["class"] for item in ide.components()):
                return
    raise TimeoutError(f"No search result for {text!r}")


def run_action(name: str) -> None:
    """Runs an action through Find Action, as a user would."""
    search_everywhere("ctrl+shift+a", name)


def open_start_page() -> None:
    # Not through the tool window button: with every tab closed it can freeze the IDE, as the plugin then opens the page from
    # inside the tool window's event.
    if not ide.find("review-start-source-diff-revisions"):
        run_action("Open Diff Review")
        if ide.wait("review-tile-source|review-start-source-diff-revisions")["name"] == "review-tile-source":
            ide.click(ide.wait("review-tile-source"))
    ide.wait("review-start-source-diff-revisions")


def hide_project_tree() -> None:
    if ide.find("Project structure tree"):
        ide.click(ide.wait("Project", "SquareStripeButton"))


def fill(name: str, value: str) -> None:
    ide.click(ide.wait(name, "TextField"))
    ide.key("ctrl+a")
    ide.type_text(value, delay=12)


def wait_counted() -> None:
    """Some views show a text such as "Counting…" while they compute."""
    ide.wait_gone(r"^(Counting|Loading|Finding|Comparing)\b.*…$")
    ide.settle()


def compare(base: str, target: str) -> None:
    """Starts a diff review of two revisions and shows its hub."""
    open_start_page()
    ide.click(ide.wait("review-start-source-diff-revisions"))
    fill("Base", base)
    fill("Target", target)
    ide.key("Tab")
    ide.wait(rf"[1-9]\d* files · {re.escape(base)} .*", timeout=30)


def start() -> None:
    ide.click(ide.wait("review-start", "JButton"))
    ide.wait("review-tile-view-wall")
    ide.settle()


def start_page() -> None:
    close_tabs()
    compare(BASE, "HEAD")
    shoot("start-page", "Start page: pick what to review; its files show on the right")
    start()
    shoot("diff-hub", "Diff Review hub: every view of the chosen comparison")


def hub() -> None:
    """Shows the review's hub, closing the views opened from it: a long tab strip would scroll the hub's tab away."""
    for _ in range(30):
        if ide.find("review-tile-source"):
            return
        ide.key("ctrl+F4")
        time.sleep(0.5)
    raise TimeoutError("No review hub is open")


def view(category: str, page: str | None = None) -> None:
    hub()
    ide.click(ide.wait(f"review-tile-view-{category}"))
    if page:
        ide.click(ide.wait(f"review-tile-view-{page}"))
    time.sleep(0.8)
    wait_counted()


def choose_level(selector: str, level: int) -> None:
    """Unfolds to [level], or to the deepest one offered."""
    ide.click(ide.wait(selector))
    ide.wait(r"\d+", "list-row")
    rows = ide.find_all(r"\d+", "list-row")
    ide.click(min(rows, key=lambda row: abs(int(row["text"]) - level)))
    ide.settle()


DIFF_VIEWS = [
    ("summaries", "summary-diff", "Summaries · Diff: a folder's diffs beside the file tree"),
    ("file-tree", "hierarchy", "File tree · Hierarchy: folders and files in columns"),
    ("file-tree", "chart-tree", "File tree · Tree: the changed files on a pannable board"),
    ("file-tree", "document", "File tree · Document: the changed files as one continuous document"),
    ("charts", "chart-lines", "Charts · Lines: added and removed lines by folder and file"),
    ("charts", "chart-circles", "Charts · Circles: the change as nested circles"),
    ("charts", "chart-radar", "Charts · Radar: the change compared on a radar"),
    ("words", "word-changes", "Words: words added and removed by the change"),
    ("words", "diff-overview", "Words · Overview: line counts and vocabulary balance"),
    ("words", "word-constructs", "Words · Constructs: source constructs added and removed"),
    ("metrics", "metric-page-metrics", "Metrics: code metrics on both sides of the change"),
    ("metrics", "metric-page-complexity", "Metrics · Complexity: function complexity before and after"),
    ("metrics", "metric-page-trend", "Metrics · Trend: a metric across a commit range"),
    ("wall", None, "Diffs wall: every changed file on one canvas"),
    ("constructs", None, "Constructs: error handling, conditions, loops and other constructs of the changed files"),
]

MOVE_VIEWS = [
    ("moves", "move-page-chart", "Moves · Chart: where each file's code went"),
    ("moves", "move-page-document", "Moves · Document: moved code linked between two files"),
]

CODE_VIEWS = [
    ("file-tree", "hierarchy", "File tree · Hierarchy: the folder's files in columns"),
    ("file-tree", "chart-tree", "File tree · Tree: the folder on a pannable board"),
    ("file-tree", "document", "File tree · Document: the folder's files as one continuous document"),
    ("charts", "chart-lines", "Charts · File metrics: lines, size and declarations by file"),
    ("charts", "chart-circles", "Charts · Circles: the folder as nested circles"),
    ("words", "code-word-page-words", "Words: the most frequent words of the source"),
    ("words", "code-word-page-constructs", "Words · Constructs: the most frequent kinds of syntax"),
    ("wall", None, "Code wall: the source of every file in scope on one canvas"),
    ("metrics", "metric-page-metrics", "Metrics: code metrics of the scope"),
    ("metrics", "metric-page-complexity", "Metrics · Complexity: the scope's functions by complexity"),
    ("constructs", None, "Constructs: where error handling, conditions and loops are"),
]


def prepare_summary_diff() -> None:
    choose_level("summary-level-selector", 7)
    ide.click(ide.wait(r"summary-diff-tree:directory:src/main/kotlin/dev/insight/review"))
    ide.settle()


def prepare_hierarchy() -> None:
    choose_level("summary-level-selector", 3)


def prepare_lines() -> None:
    for folder in ("src", "src/main", "src/main/kotlin", "src/main/kotlin/dev", "src/main/kotlin/dev/insight"):
        # The view remembers what is unfolded; the label says what a click would do.
        if fold := ide.find(f"Unfold {folder}"):
            ide.click(fold)


def prepare_radar() -> None:
    # A folder without subfolders has no levels to choose from.
    if ide.find("charts-radar-level-selector"):
        choose_level("charts-radar-level-selector", 3)


def reset_document_zoom() -> None:
    """The view remembers its zoom."""
    if (reset := ide.wait("document-zoom-reset"))["enabled"]:
        ide.click(reset)


def prepare_source_document() -> None:
    prepare_document()
    # From the left edge, as the view remembers its position too, past the empty column before the files. The folder cards show
    # on their right.
    ide.scroll((900, 600), -60, modifier="shift", delay=0.02)
    ide.scroll((900, 600), 13, modifier="shift")


def prepare_document() -> None:
    reset_document_zoom()
    for _ in range(3):
        ide.click(ide.wait("document-zoom-out"))


def prepare_trend() -> None:
    ide.click(ide.wait("HEAD.*", "TextField"))
    ide.key("ctrl+a")
    ide.type_text(TREND_RANGE, delay=12)
    ide.click(ide.wait("trend-analyze"))
    ide.wait_gone("trend-idle", exact=True)
    ide.wait_gone("Calculating metrics.*", timeout=300)


PREPARE = {
    "summary-diff": prepare_summary_diff,
    "hierarchy": prepare_hierarchy,
    "chart-lines": prepare_lines,
    "chart-radar": prepare_radar,
    "document": prepare_document,
    "code-document": prepare_source_document,
    "metric-page-trend": prepare_trend,
}


def capture_views(prefix: str, views) -> None:
    for category, page, caption in views:
        view(category, page)
        if prepare := PREPARE.get(f"{prefix}-{page}") or PREPARE.get(page):
            prepare()
        shoot(f"{prefix}-{(page or category).removeprefix(f'{prefix}-')}", caption)


def diff_views() -> None:
    capture_views("diff", DIFF_VIEWS)


def moves() -> None:
    """Moved code, on a range of refactoring commits that split one large file."""
    close_tabs()
    compare(MOVES_BASE, MOVES_TARGET)
    start()
    capture_views("moves", MOVE_VIEWS)


def pick_folder(folder: str) -> None:
    close_tabs()
    open_start_page()
    ide.click(ide.wait("review-start-source-code-folder"))
    fill("Path", folder)
    # Past the Exclude field, whose blinking caret would keep the picture from settling.
    ide.key("Tab", "Tab")
    # The page lists the files half a second after the last edit.
    time.sleep(1)
    ide.wait(r"[1-9]\d* files (in scope|· \d+ skipped.*)")
    ide.settle()


def code_views() -> None:
    pick_folder(CODE_FOLDER)
    shoot("code-start-page", "Start page: a code review of one folder")
    start()
    capture_views("code", CODE_VIEWS)
    # Last, as the tiles show the counts of the views opened so far.
    hub()
    shoot("code-hub", "Code Review hub: every view of the chosen folder")


def code_radar() -> None:
    pick_folder(RADAR_FOLDER)
    start()
    capture_views("code", [("charts", "chart-radar", "Charts · Radar: a folder's files compared on a radar")])


def report_viewer() -> None:
    close_tabs()
    compare(BASE, "HEAD")
    start()
    ide.click(ide.wait("review-tile-tool-report-viewer"))
    ide.click(ide.wait("report-viewer-file-filter"))
    ide.type_text(REPORT)
    ide.click(ide.wait(re.escape(REPORT), "list-row"), count=2)
    ide.wait("report-viewer-pane")
    shoot("report-viewer", "Report viewer: file paths and symbols in a report open the code")


def open_symbol(place: str) -> None:
    """Opens file:line:column through Go to File."""
    search_everywhere("ctrl+shift+n", place)
    ide.settle()


def call_graph() -> None:
    close_tabs()
    open_symbol(SYMBOL)
    run_action("Show Call Graph")
    ide.wait("Call Graph: .*", "EditorTabLabel")
    ide.wait(r"\d+ functions? · \d+ calls?")
    shoot("call-graph", "Call graph: callers on the left, callees on the right")


def open_canvas() -> None:
    run_action("Canvas Session")
    ide.wait("canvas-root")
    ide.settle()


def without_saved_canvas() -> None:
    """Opens the sample file with no canvas session of an earlier capture: the plugin would reopen it with its cards."""
    close_tabs()
    open_symbol(SYMBOL)
    open_canvas()
    while ide.find("canvas-card-.*", "CanvasCardView"):
        ide.click(ide.wait("Session ▾", "JButton"))
        ide.click(ide.wait("Delete current session.*", "ActionMenuItem"))
        ide.click(ide.wait("Yes", "DialogWrapper"))
        time.sleep(1)
        ide.settle()
    close_tabs()
    open_symbol(SYMBOL)


def canvas_session() -> None:
    without_saved_canvas()
    open_canvas()
    shoot("canvas-session", "Canvas session: the file's source, with links to the declarations it uses")
    open_card("CallGraphNode")
    ide.click(ide.wait("CallGraphAnalyzer.kt", "ActionLink"))
    ide.settle()
    open_card("PsiLines")
    shoot("canvas-session-cards", "Canvas session: a clicked name opens as a card, joined to the code it came from")
    for _ in range(5):
        ide.click(ide.wait("−", "JButton"))
    # The IDE shows a font size hint over the zoomed source for a few seconds.
    ide.wait_gone("Reset to .*")
    shoot("canvas-session-overview", "Canvas session: zoomed out, showing the file and the cards opened from it")


def open_card(symbol: str) -> None:
    """Clicks [symbol] in the source of a canvas card, which opens its declaration as another card."""
    ide.click(ide.wait_text(symbol))
    ide.wait(symbol, "CanvasTitleLabel")
    ide.settle()


def side_by_side() -> None:
    """The first run resolves the references of the whole project, which takes several minutes."""
    close_tabs()
    open_symbol(SYMBOL)
    run_action("Open Side by Side")
    ide.wait("Side by side: .*", "EditorTabLabel", timeout=1200)
    ide.settle()
    shoot("side-by-side", "Side by side: a function's source beside its callers and callees")


SCENES = {
    "start-page": start_page,
    "diff-views": diff_views,
    "moves": moves,
    "code-views": code_views,
    "code-radar": code_radar,
    "report-viewer": report_viewer,
    "call-graph": call_graph,
    "canvas-session": canvas_session,
    "side-by-side": side_by_side,
}


def ready() -> None:
    """Waits for the first indexing, which the plugin's code analysis needs."""
    ide.wait_gone("Analyzing project|Indexing|Scanning", timeout=600)
    hide_project_tree()


def write_manifest() -> None:
    """Adds the new captions to those of earlier runs."""
    OUT.mkdir(parents=True, exist_ok=True)
    manifest = OUT / "manifest.json"
    known = {shot["file"]: shot for shot in json.loads(manifest.read_text(encoding="utf-8"))} if manifest.exists() else {}
    known.update({shot["file"]: shot for shot in shots})
    manifest.write_text(json.dumps(list(known.values()), indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def main(names: list[str]) -> int:
    unknown = [name for name in names if name not in SCENES]
    if unknown:
        sys.exit(f"Unknown scenes: {', '.join(unknown)}. Known: {', '.join(SCENES)}")
    failed = []
    ready()
    for name in names or SCENES:
        print(name)
        try:
            # After a start the IDE can open the project tree later than the project.
            hide_project_tree()
            SCENES[name]()
        except Exception:
            traceback.print_exc()
            ide.screenshot(OUT / "failures" / f"{name}.png")
            failed.append(name)
        write_manifest()
    if failed:
        print(f"Failed: {', '.join(failed)}; see {OUT / 'failures'}", file=sys.stderr)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
