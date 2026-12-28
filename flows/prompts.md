# Prompts flow

Every request the plugin sends to a language model or to the Decisions API is described as a prompt pipeline: its editable texts, its tools, and a preview on sample data. Users' edits replace the bundled defaults, are stored apart from the other [settings](settings.md), and can be deleted from [Manage Stored Data](data-management.md). Without edits, requests are built from the bundled texts alone.

A feature owns its pipelines and builds its requests from an immutable snapshot of the prompts in effect, taken once per chat turn or background job. Edits therefore apply to the next turn or job. An edit that no longer fits, for example after an upgrade, is ignored in favor of the default. The preview calls the same builders as the real request.

## Adding a pipeline

Copy the exemplar that is closest, in the feature's own package: declare the parts and the pipeline, pass the snapshot to the workflow, and register the pipeline with the package's prompt contributor in `plugin.xml`. The contract test then checks it without further changes.

- [ChatPrompts.kt](../src/main/kotlin/dev/insight/chat/ChatPrompts.kt) — a chat: system and user prompts, a shared part, and tools
- [CodeHeatmapPrompts.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapPrompts.kt) — a Decisions request, with cached answers

Entry points for further exploration:

- [prompts](../src/main/kotlin/dev/insight/prompts/) — parts, pipelines, snapshots, and customizations
- [PromptSettings.kt](../src/main/kotlin/dev/insight/settings/PromptSettings.kt) — stored edits and the configured snapshot
- [PromptPipelineContractTest.kt](../src/test/kotlin/dev/insight/prompts/PromptPipelineContractTest.kt) — what every pipeline must satisfy
