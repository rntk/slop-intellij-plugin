#!/usr/bin/env bash
# Starts or stops the IDE on a virtual display: 1600x1000 at 2x, so captures are 3200x2000.
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/env.sh"

run_dir="$CAPTURE_HOME/run"
mkdir -p "$run_dir"

running() { [[ -f "$run_dir/$1.pid" ]] && kill -0 "$(cat "$run_dir/$1.pid")" 2>/dev/null; }

start() {
  export DISPLAY="$CAPTURE_DISPLAY" XCURSOR_SIZE=48
  if ! running xvfb; then
    setsid Xvfb "$DISPLAY" -screen 0 3200x2000x24 >"$run_dir/xvfb.log" 2>&1 &
    echo $! >"$run_dir/xvfb.pid"
    sleep 2
    sed 's#</applications>#<application class="jetbrains-*" type="normal"><decor>no</decor></application></applications>#' \
      /etc/xdg/openbox/rc.xml >"$run_dir/openbox.xml"
    setsid openbox --config-file "$run_dir/openbox.xml" >"$run_dir/openbox.log" 2>&1 &
    echo $! >"$run_dir/openbox.pid"
  fi
  if running ide; then
    echo "The IDE is already running."
    return
  fi

  cat >"$run_dir/idea.properties" <<EOF
idea.config.path=$PROFILE_DIR/config
idea.system.path=$PROFILE_DIR/system
idea.plugins.path=$PROFILE_DIR/plugins
idea.log.path=$PROFILE_DIR/log
EOF
  # The first-run options are the ones Gradle's runIde task uses for a development IDE.
  cat >"$run_dir/idea.vmoptions" <<EOF
-Xmx4096m
-javaagent:$CAPTURE_HOME/agent/capture-agent.jar=$CAPTURE_PORT
-Dsun.java2d.uiScale=2
-Dsun.java2d.vulkan=false
-Dawt.toolkit.name=XToolkit
-Djb.privacy.policy.text=<!--999.999-->
-Djb.consents.confirmation.enabled=false
-Didea.trust.all.projects=true
-Didea.initially.ask.config=never
-Dide.show.tips.on.startup.default.value=false
-Dide.no.platform.update=true
-Dexternal.system.auto.import.disabled=true
EOF
  IDEA_PROPERTIES="$run_dir/idea.properties" IDEA_VM_OPTIONS="$run_dir/idea.vmoptions" \
    setsid env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS "$IDE_DIR/bin/idea" "$SAMPLE_DIR" >"$run_dir/ide.log" 2>&1 &
  echo $! >"$run_dir/ide.pid"
  python3 "$CAPTURE_DIR/driver.py" ready
}

stop() {
  for name in ide openbox xvfb; do
    if running "$name"; then
      kill "$(cat "$run_dir/$name.pid")"
      for _ in $(seq 20); do running "$name" || break; sleep 1; done
    fi
    : >"$run_dir/$name.pid"
  done
}

case "${1:-}" in
  start) start ;;
  stop) stop ;;
  *) echo "Usage: $0 start|stop" >&2; exit 2 ;;
esac
