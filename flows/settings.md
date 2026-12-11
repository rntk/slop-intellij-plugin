# Settings flow

The Insight settings page configures the language models used by chats and background analyses. Readers maintain a list of named models across providers, choose a default, and adjust options per model. Chats can switch to another model per turn.

Credentials stay in the IDE password safe. Settings are validated before they are applied, and stored data is also managed from [Manage Stored Data](data-management.md).

Entry points for further exploration:

- [ChatSettingsConfigurable.kt](../src/main/kotlin/dev/insight/settings/ChatSettingsConfigurable.kt) — settings page
- [ChatSettings.kt](../src/main/kotlin/dev/insight/settings/ChatSettings.kt) — persisted settings
- [ModelListEditor.kt](../src/main/kotlin/dev/insight/settings/ModelListEditor.kt) — model list editing
- [llm](../src/main/kotlin/dev/insight/llm/) — provider clients
