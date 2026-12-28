# Shared settings of the capture scripts; override any of them in the environment.
CAPTURE_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd -- "$CAPTURE_DIR/.." && pwd)"
export CAPTURE_HOME="${CAPTURE_HOME:-$HOME/.cache/insight-capture}"
IDE_VERSION="${IDE_VERSION:-2026.3.2}"
IDE_DIR="${IDE_DIR:-$CAPTURE_HOME/idea-$IDE_VERSION}"
PROFILE_DIR="$CAPTURE_HOME/profile"
# The IDE shows this folder's name, so it is what readers see in the screenshots.
SAMPLE_DIR="$CAPTURE_HOME/insight-workbench"
SAMPLE_COMMIT="${SAMPLE_COMMIT:-831aa19}"
JAVA_21_HOME="${JAVA_21_HOME:-$(dirname -- "$(dirname -- "$(readlink -f -- "$(command -v javac)")")")}"
export CAPTURE_PORT="${CAPTURE_PORT:-17654}"
export CAPTURE_DISPLAY="${CAPTURE_DISPLAY:-:7}"
