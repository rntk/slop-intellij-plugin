# Insight Workbench

A Kotlin plugin for JetBrains IDEs that combines interactive codebase visualization, flow and call analysis, diff review, and LLM-assisted exploration using native IDE and Swing components.

## Overview

- **Application & Call Graphs**: Multi-language static analysis and interactive views for exploring project structure, symbol relationships, call hierarchies, side-by-side source flows, and control-flow charts.
- **Diff Review**: Canvas-based workspace for reviewing working-tree or historical VCS changes with scoped tabs, flow mapping, and source-grounded annotations.
- **Code Review**: Canvas-based workspace for understanding the code in the project or a folder, with chat tools, summaries from the whole scope down to each file and the parts of large files, and topics.
- **Prompt Constructor**: A separate tool window for searching Markdown prompts and appendices, composing a persistent draft, previewing, copying, and saving or exporting it. Open it from Tools → Insight Workbench → Open Prompt Constructor. Choose a library folder containing `prompts/` and `appendices/` (for the example, choose `pgen-ui/data`). New libraries default to `.insight/prompt-library` in the project; starter templates can be added from the panel.
- **LLM Chat & Tooling**: Configurable local and hosted LLM integration equipped with read-only project tools for codebase Q&A, enrichment, and guided chart navigation.
- **Storage & Data**: Settings → Tools → Insight Storage & Data (or Tools → Insight Workbench → Manage Stored Data…) lists the caches, API logs, saved sessions, preferences, and settings Insight keeps for this project, the IDE, and other projects, and deletes or cleans them on confirmation.
- **Utilities**: Standalone API clients for structured evaluation.

Code analysis supports Java, Kotlin, Python, Go, Rust, JavaScript and TypeScript when the corresponding IDE language plugin is installed. Rust support uses the JetBrains Rust plugin (`com.jetbrains.rust`), including functions, methods, trait declarations, structs, enums, fields, bindings, imports and call sites.

## Build & Run

Settings → Tools → Insight Chat includes separate maximum concurrent request limits for the LLM and Decisions APIs. Each limit is shared across jobs and projects in the IDE. Excess requests wait without blocking the UI, and applying a new limit also affects existing clients. Individual jobs may use fewer requests than the configured maximum.

Settings list any number of named LLM models, several of one provider included (for example a fast and a deep model of the same API), each with its own endpoint, model ID, API key, and options. The **Default model** serves background analyses and new chats; every chat can switch models from the model picker by its input and continue the same conversation, and each reply is labeled with the model that wrote it.

Each model also has a **Context window (tokens)** setting; the Decisions API has its own input limit. Set it to the capacity supported by your selected model and server. LLM windows include input and output, with the requested output budget reserved first. The plugin estimates input at four serialized characters per token; server tokenization and limits remain authoritative. Zero preserves existing budgets. Changes apply to new chats and jobs. Chat evicts older context as needed; requests that still exceed the configured estimate fail locally with an explanation.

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

## Entry Points

- [`build.gradle.kts`](build.gradle.kts) — Build configuration, target platform settings, and Gradle tasks.
- [`docker.sh`](docker.sh) — Containerized build, test, and artifact export workflow.
- [`flows/flowchart.md`](flows/flowchart.md) — Design notes for flow charts and interactive chart chat.
- [`flows/code-review.md`](flows/code-review.md) — High-level overview of Code Review.
- [`flows/canvas-session.md`](flows/canvas-session.md) — High-level overview of Canvas sessions: walking the code graph with a chat per card.
- [`flows/prompt-constructor.md`](flows/prompt-constructor.md) — High-level overview of Prompt Constructor.
- `META-INF/plugin.xml` (under `src/main/resources/`) — Plugin descriptor registering tool windows, actions, settings, and language extensions.
