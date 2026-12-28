# Insight Workbench

A Kotlin plugin for JetBrains IDEs that combines interactive codebase visualization, call analysis, diff review, and LLM-assisted exploration using native IDE and Swing components.

## Overview

Two review flows share one shell (single tool window, Start page, per-review hub of views) and one canvas:

- **Code Review**: understand a project or folder through hierarchical, source-linked [summaries](flows/summaries.md), topics, [deep topics](flows/deep-topics.md) (declaration level), [atoms](flows/atoms.md), metrics, and syntax constructs.
- **Diff Review**: review a working-tree or historical VCS comparison with change groups, a step-by-step [walkthrough](flows/diff-walkthrough.md), [diffs wall](flows/diffs-wall.md), [word changes](flows/diff-words.md), and [moved code](flows/diff-moves.md).
- **Views**: Summaries (Split, Outline, Explorer, Tree), File tree (Hierarchy, Tree, Document), Charts (metrics, Circles, Radar), Topics, Words, Metrics (complexity, Git trend), and Heatmap ([code heatmap](flows/code-heatmap.md), [code match](flows/code-match.md)) for free-form relevance queries.
- **Call Graphs**: static caller/callee views and side-by-side [source call chains](flows/callgraph.md).
- **Canvas Sessions**: explore code as connected cards with a chat per card; layouts and conversations are saved and reopenable ([details](flows/canvas-session.md)).
- **Chat**: read-only, tool-using assistant per review or card; tools run through a project sandbox, the context window is budgeted, and models can be switched mid-conversation ([details](flows/chats.md)).
- **Tools & Data**: [report viewer](flows/report-viewer.md), [API traffic logs](flows/api-logs.md), and [stored data management](flows/data-management.md) (Settings → Tools → Insight Chat → Storage & Data).

Review state is saved per source snapshot; analyses run as background LLM pipelines started from the views, not from chat. Brief per-feature notes live in [`flows/`](flows/).

Analysis supports Java, Kotlin, Python, Go, Rust (JetBrains Rust plugin), JavaScript and TypeScript, when the IDE's language plugin is installed.

## Tech

- Kotlin, Java 21, Gradle; IntelliJ Platform plugin built against IU 2025.2.4 (`sinceBuild` 252, open-ended range); native IDE and Swing UI.
- LLM access: any number of named models (endpoint, model ID, key, context window) with a default for background jobs; keys stay in the IDE password safe.
- Decisions API (yes/no, choice, score judgments) with TypeSafe System One or Google Gemini backends.
- Request concurrency limits for LLM and Decisions are shared IDE-wide; input is estimated at ~4 chars/token and over-budget requests fail locally.
- Workflows take injected completion/decision ports, so they are testable without the IDE.

Configure models and limits in Settings → Tools → Insight Chat.

## Build & Run

For local builds, set `JAVA_HOME` (and the IDE's Gradle JVM setting) to a patched JDK 21, such as Eclipse Temurin 21.0.13.1+2 or a later JDK 21 update. The Gradle toolchain selects Java 21 by major version.

Run the plugin in a development IDE instance:

```sh
./gradlew runIde
```

Run tests, package the plugin, and verify its structure:

```sh
./gradlew test buildPlugin verifyPluginStructure
```

Before every release, also run the Plugin Verifier (`./build.sh release` in agent containers). With the open-ended compatibility range it is the main protection against binary incompatibilities with newer IDEs; it downloads several IDEs:

```sh
./gradlew test buildPlugin verifyPluginStructure verifyPlugin
```

For containerized builds and checks without a local toolchain, use the Docker helper (coding agents running in `.code_agents/` containers use `./build.sh` instead; see [AGENTS.md](AGENTS.md)):

```sh
./docker.sh help
./docker.sh check
```

Both helpers accept `lint` to check Kotlin style, `format` to apply fixes in place, and `coverage` to run tests and generate Kover reports. `check`, `build`, and any other task that packages the plugin also run lint and fail on violations.

## Entry Points

- [`build.gradle.kts`](build.gradle.kts) — build configuration and target platform.
- [`docker.sh`](docker.sh) — containerized build, test, and artifact export.
- [`flows/`](flows/) — brief per-feature overviews with code entry points.
- `src/main/resources/META-INF/plugin.xml` — tool windows, actions, settings, language extensions.
