#!/usr/bin/env bash
# Prepares everything the captures need under $CAPTURE_HOME: IntelliJ IDEA, the plugin built from this checkout, a separate
# clone of this repository as the sample project, and the capture agent. Safe to rerun; finished downloads are kept.
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/env.sh"

missing=()
for tool in Xvfb openbox xdotool ffmpeg javac unzip curl python3; do
  command -v "$tool" >/dev/null || missing+=("$tool")
done
if (( ${#missing[@]} > 0 )); then
  printf 'Missing tools: %s\nOn Ubuntu: apt-get install -y xvfb openbox xdotool ffmpeg openjdk-21-jdk-headless unzip curl python3 fonts-inter fonts-jetbrains-mono\n' "${missing[*]}" >&2
  exit 1
fi

mkdir -p "$CAPTURE_HOME"

if [[ ! -x "$IDE_DIR/bin/idea" ]]; then
  echo "Downloading IntelliJ IDEA $IDE_VERSION..."
  archive="$CAPTURE_HOME/idea-$IDE_VERSION.tar.gz"
  curl -fsSL --retry 4 -o "$archive" "https://download.jetbrains.com/idea/idea-$IDE_VERSION.tar.gz"
  expected="$(curl -fsSL "https://download.jetbrains.com/idea/idea-$IDE_VERSION.tar.gz.sha256" | cut -d' ' -f1)"
  echo "$expected  $archive" | sha256sum --check --quiet
  mkdir -p "$IDE_DIR"
  tar -xzf "$archive" -C "$IDE_DIR" --strip-components=1
  rm "${archive:?}"
fi

if [[ "${SKIP_BUILD:-0}" != 1 && -z "${PLUGIN_ZIP:-}" ]]; then
  echo "Building the plugin..."
  # Maven Central can answer 429 to a cold cache; every attempt keeps what it has downloaded.
  for attempt in 1 2 3 4 5; do
    "$REPO_DIR/build.sh" build --max-workers=2 >"$CAPTURE_HOME/build.log" 2>&1 && break
    if (( attempt == 5 )) || ! grep -q 'status code 429' "$CAPTURE_HOME/build.log"; then
      echo "The plugin build failed; see $CAPTURE_HOME/build.log" >&2
      exit 1
    fi
    sleep $((attempt * 15))
  done
fi
# PLUGIN_ZIP installs a plugin built elsewhere, such as from another branch.
plugin_zip="${PLUGIN_ZIP:-$(ls -t "$REPO_DIR"/build/distributions/*.zip | head -1)}"
plugin_folder="$(python3 -c 'import sys, zipfile; print(zipfile.ZipFile(sys.argv[1]).namelist()[0].split("/")[0])' "$plugin_zip")"
mkdir -p "$PROFILE_DIR/plugins"
# An older build's jars must not stay beside the new ones.
rm -rf "${PROFILE_DIR:?}/plugins/${plugin_folder:?}"
unzip -q "$plugin_zip" -d "$PROFILE_DIR/plugins"

mkdir -p "$CAPTURE_HOME/agent"
javac -d "$CAPTURE_HOME/agent/classes" "$CAPTURE_DIR/agent/CaptureAgent.java"
printf 'Premain-Class: CaptureAgent\n' >"$CAPTURE_HOME/agent/manifest.txt"
jar --create --file "$CAPTURE_HOME/agent/capture-agent.jar" --manifest "$CAPTURE_HOME/agent/manifest.txt" -C "$CAPTURE_HOME/agent/classes" .

# A fixed commit keeps the sample, and so the captures, the same from run to run.
if [[ ! -d "$SAMPLE_DIR/.git" ]]; then
  git clone --quiet --no-local "$REPO_DIR" "$SAMPLE_DIR"
fi
if ! git -C "$SAMPLE_DIR" rev-parse --quiet --verify "$SAMPLE_COMMIT~1^{commit}" >/dev/null; then
  echo "Commit $SAMPLE_COMMIT or its parent is missing. Run 'git fetch --deepen=100' in $REPO_DIR, delete $SAMPLE_DIR, and rerun." >&2
  exit 1
fi
git -C "$SAMPLE_DIR" checkout --quiet -B main "$SAMPLE_COMMIT"
# Start without the layout, reviews and canvas sessions of the previous run; only untracked files of the sample are removed.
git -C "$SAMPLE_DIR" clean -fdxq -- .idea .insight
python3 "$CAPTURE_DIR/sample_project.py" "$SAMPLE_DIR" "$IDE_DIR" "$PROFILE_DIR" "$JAVA_21_HOME"
echo "Ready. Start the IDE with $CAPTURE_DIR/ide.sh start"
