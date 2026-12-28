# Settings flow

The Insight settings page configures the language models used by chats and background analyses. Readers maintain a list of named models across providers, choose a default, and adjust options per model. Chats can switch to another model per turn.

Credentials stay in the IDE password safe. Settings are validated before they are applied, and stored data is managed on the [Storage & Data](data-management.md) subpage.

## Decisions

In **Settings → Tools → Insight Chat**, use the **Decisions API** group to choose a backend for features that use yes/no, choice, and score judgments.

- **TypeSafe System One** is the default. Enter the server URL and its API key. An empty URL uses `http://localhost:18989`. The key is optional for a local server.
- **Google Gemini Decision 2** and **Google Gemini Decision 1** require a Gemini API key in the Decisions group. Requests send the workflow's text and serialized JSON, which can include source code and diffs, to Google's `/v1beta/decisions` endpoint. [Google Decisions API documentation](https://aistudio.google.com/docs/decisions-api)

The two backends have separate password-safe entries. The Decisions concurrency limit and optional context window apply to the selected backend. Changes apply to new jobs.

## Prompts

In **Settings → Tools → Insight Chat → Prompts**, readers see and edit the texts and tools of every request the plugin sends, with a preview on sample data. The page is generated from the registered [prompt pipelines](prompts.md), so new ones appear without changes to it. Edits stay in a draft until they are applied. A text shared by several pipelines is one edit for all of them.

Entry points for further exploration:

- [ChatSettingsConfigurable.kt](../src/main/kotlin/dev/insight/settings/ChatSettingsConfigurable.kt) — settings page
- [ChatSettings.kt](../src/main/kotlin/dev/insight/settings/ChatSettings.kt) — persisted settings
- [ModelListEditor.kt](../src/main/kotlin/dev/insight/settings/ModelListEditor.kt) — model list editing
- [PromptSettingsModel.kt](../src/main/kotlin/dev/insight/settings/prompts/PromptSettingsModel.kt) — draft and rules of the Prompts page
- [llm](../src/main/kotlin/dev/insight/llm/) — provider clients
- [decisions](../src/main/kotlin/dev/insight/decisions/) — typed Decisions requests and responses
