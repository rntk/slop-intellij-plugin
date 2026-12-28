# Documentation captures

Scripts that run the plugin in a real IntelliJ IDEA on a virtual display and capture it for the documentation: screenshots
of each view, and screencasts with step captions. They cover the views that need no LLM or Decisions API, and use this
repository as the sample code.

```sh
docs-capture/run.sh
```

The first run downloads IntelliJ IDEA (1.8 GB) and the plugin's build dependencies. `setup.sh` lists the system packages it
needs. Everything is written under `$CAPTURE_HOME` (default `~/.cache/insight-capture`), nothing into this checkout:

- `out/screenshots/*.png`: 3200x2000, a 1600x1000 screen at 2x
- `out/screencasts/*.mp4` and `.vtt`: 1600x1080 at 30 fps, with the steps shown under the picture and as a caption file
- `out/manifest.json`: a caption for each screenshot
- `out/failures/*.png`: the screen where a scene failed

A run takes about 20 minutes after the downloads. It exits with 1 when a scene fails; the other scenes still run.

## Working on one scene

```sh
docs-capture/setup.sh                    # SKIP_BUILD=1 keeps the last plugin build
docs-capture/ide.sh start
python3 docs-capture/capture.py moves    # scene names are in SCENES
python3 docs-capture/record.py canvas-session
python3 docs-capture/driver.py find Radar    # components on screen whose name or text matches
docs-capture/ide.sh stop
```

## Updating the docs site

The site's pages and images are on the `page` branch. Check that branch out in a second folder, build the plugin there, so
the pictures match the pages, and export the images into it:

```sh
PLUGIN_ZIP=<page checkout>/build/distributions/<plugin>.zip docs-capture/setup.sh
docs-capture/ide.sh start
python3 docs-capture/capture.py
python3 docs-capture/export.py <page checkout>/docs/img    # or only some: ... docs/img diff-wall code-hub
```

`export.py` cuts off the window around the view and writes WebP files of 10 to 170 KB. It needs Pillow. The
captions are in the site's own content files; `scripts/docs/README.md` on that branch explains how to rebuild the pages.

## How it works

- `setup.sh` downloads the IDE, builds the plugin with `build.sh`, and clones this repository as the sample project.
  `sample_project.py` writes the project's `.idea` files, so the IDE does not run a Gradle import, and an IDE profile without
  balloons, a blinking caret or data sharing.
- `agent/CaptureAgent.java` runs inside the IDE and reports the components on screen, with their names and bounds, on a
  loopback port. `driver.py` finds controls through it and then clicks and types with `xdotool`, so scenes do not depend on
  pixel positions. A renamed component or tile breaks a scene; `driver.py find` shows the new name.
- `driver.py` waits until the picture stops changing before each screenshot.
- The sample is pinned to `SAMPLE_COMMIT` in `env.sh`, and the revisions and files that scenes open are constants at the top
  of `capture.py`. Change them together. A shallow clone needs enough history to contain them.

## Settings

Set in the environment; see `env.sh`: `CAPTURE_HOME`, `CAPTURE_OUT`, `IDE_VERSION`, `SAMPLE_COMMIT`, `CAPTURE_DISPLAY`,
`CAPTURE_PORT`.

## Limits

- Summaries, topics, walkthroughs, atoms and chats need an LLM, and the heatmap and code match need the Decisions API. They
  are not captured.
- The scenes open the Start page from the Tools menu. Its tool window button can freeze the IDE when no tab is open.
- "Open Side by Side" resolves the references of the whole project first, about 8 minutes on 4 cores. Its scene is last, as the
  progress would show in the other pictures.
- The sample's libraries are the IDE's own jars, which lack JUnit and the platform test framework, so test files show
  unresolved names.
- The IDE runs without a subscription, so its "Start Free Trial" button is visible in the toolbar.
