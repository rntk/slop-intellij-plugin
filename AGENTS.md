# Agent Instructions

Insight Workbench is an IntelliJ Platform plugin written in Kotlin (Java 21, Gradle, JUnit 4). See [README.md](README.md) for features and entry points.

For IntelliJ Platform plugin changes, use the [IntelliJ Platform plugin skill](.agents/skills/intellij-platform-plugin/SKILL.md) and open the reference that matches the change.

## Build and test

Use `./build.sh` for compile, test, and packaging. Don't call `./gradlew` or `./docker.sh` directly; Docker isn't available in agent containers.

| Goal | Command | Typical time (warm) |
| --- | --- | --- |
| Compile main and test sources | `./build.sh compile` | ~15 s up-to-date, ~1.5 min full |
| Run one test class or pattern | `./build.sh test --tests 'dev.insight.chat.*'` | depends on scope |
| Run all unit tests | `./build.sh test` | ~2 min |
| Package and verify the plugin | `./build.sh build` | |
| Check or fix Kotlin style | `./build.sh lint` / `./build.sh format` | |
| Lint, tests, package, verify (before finishing) | `./build.sh check` | |
| `check` plus the Plugin Verifier (before every release) | `./build.sh release` | downloads several IDEs |
| Any other Gradle task | `./build.sh gradle <tasks...>` | |

`./build.sh help` lists commands; extra arguments pass through to Gradle.

### Why build.sh

- **The IntelliJ IDEA Ultimate SDK, Python/Go plugins, and dependencies are cached** in `.gradle/agent-home/`, shared across agent images and container restarts. Don't delete it, change `GRADLE_USER_HOME`, or pass `-g`/`--gradle-user-home`; that would download several GB again.
- A separate project cache (`.gradle/agent-project/`) avoids locking the host IDE's cache.
- Builds serialize with `./docker.sh` and other agents via `.gradle/build.lock`. If it prints `waiting...`, let the current build finish; don't kill it.
- Builds run without a Gradle daemon because daemons in separate containers can hold cache locks and time out.

### Working efficiently

- Use the narrowest command while editing: `./build.sh compile`, then `./build.sh test --tests '<Class or pattern>'` for affected tests. Run `./build.sh check` at the end.
- Add `--offline` when dependencies haven't changed to avoid downloads.
- Avoid `--rerun-tasks`, `clean`, and `--refresh-dependencies` unless diagnosing a build issue; incremental builds and up-to-date tests are faster.
- `./build.sh verify` (`verifyPlugin`) checks binary compatibility against the build SDK, stable IntelliJ IDEA branches from 2025.3 onward, and the latest stable WebStorm and PyCharm. It can download several full IDEs.
- `runIde` requires a display and won't work in agent containers.
- Reports: `build/reports/tests/test/index.html`; per-class XML: `build/test-results/test/`. Find failures with `grep -l '<failure' build/test-results/test/*.xml`.
- Tests run headless. Swing and Java2D use fonts already installed in the agent image.
- **Always delegate testing to a subagent** when running full test suites or tests that generate long outputs.
- The subagent should execute the tests, analyze the log files/terminal output, and report back only the critical details (e.g., overall pass/fail status and a concise summary of specific failures).
- **Do not** dump full test outputs/logs into the main conversation history.

## Use Cheaper and Faster Models for Subagents

When delegating tasks to subagents, optimize for speed and cost. High-reasoning frontier models (like Gemini Pro, Opus/Fable or GPT-6 Astra/Sol) are not always necessary for routine tasks.

### Guidelines:

- Select faster, lightweight, and cost-effective models for subagents unless complex reasoning, planning, or architecture design is required.
- **Recommended models for routine subagent tasks:**
  - **Gemini:** Gemini Flash, Hydrogen models
  - **Claude:** Claude Sonnet / Haiku
  - **OpenAI:** GPT mini, Luna, Terra

## Project layout

- `src/main/kotlin/dev/insight/`: plugin sources by feature (`chat`, `codereview`, `diff`, `callgraph`, `entrypoints`, ...).
- `src/main/resources/META-INF/`: `plugin.xml` and optional per-language descriptors (`dev.insight.workbench-call-graph-*.xml`, `dev.insight.workbench-diff-git.xml`).
- `src/test/kotlin/dev/insight/`: JUnit 4 and IntelliJ Platform tests mirroring the main package structure.
- `flows/`: design notes for the larger features.
- `docs-capture/`: scripts that run the plugin in a real IDE on a virtual display and capture documentation screenshots and screencasts; see its [README](docs-capture/README.md).
- `build.gradle.kts`: target platform (built against IU 2025.2.4, `sinceBuild` 252, open-ended compatibility range).

## LLM workflow design

- Inject `CompletionFn` and `DecisionFn` and any tools, evidence providers, or caches into workflow constructors. Keep client configuration, IDE reads, and Swing updates in service/UI adapters so workflows can run with fake ports in plain JUnit tests.
- Pass input and progress callbacks to workflow methods; retain descriptive entry points such as `summarize`, `find`, or `run`.
- Keep prompt construction, source-range calculations, request estimates, and HTML rendering in non-Swing files. Test these functions without `BasePlatformTestCase`; reserve platform tests for IDE integration.
- Compose tool policies with named decorators in the `agent` package, alongside `ChatTool`, rather than embedding anonymous wrappers in workflows.
- Pass the tools every turn needs as the tool list, and register the rest by topic in a `ToolRegistry` passed as `registry`; the model loads them with `search_tools`, which never offers a tool the turn already has.
