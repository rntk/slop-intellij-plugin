# Data management flow

Manage Stored Data opens the **Settings → Tools → Insight Chat → Storage & Data** page, where users can inspect Insight Workbench data associated with the current project, the IDE, and other projects. The page supports removing stored data and cleaning regenerable caches across contributors.

The storage manager gathers data from feature contributors and carries out the requested operations. Each contributor connects its feature's stored data to the management flow.

Model and provider options live on the parent [Settings](settings.md) page.

Entry points for further exploration:

- [StorageConfigurable.kt](../src/main/kotlin/dev/insight/storage/ui/StorageConfigurable.kt) — action and settings page
- [IdeStoredDataManager.kt](../src/main/kotlin/dev/insight/storage/IdeStoredDataManager.kt) — storage management
- [StorageContributor.kt](../src/main/kotlin/dev/insight/storage/StorageContributor.kt) — feature contributions
