# Data management flow

Manage Stored Data opens the Storage & Data settings page, where users can inspect Insight Workbench data associated with the current project, the IDE, and other projects. The page supports removing stored data and cleaning caches.

The storage manager gathers data from feature contributors and carries out the requested operations. Each contributor connects its feature's stored data to the management flow.

Close review tabs before clearing [Atoms](atoms.md) data to discard in-memory results and partial viewed marks. **Clean Caches** removes saved Atoms merge plans and summaries under **Review cache** for the current project and under the project cache items for closed projects. Use **Delete / Clear** on an individual cache, including the cache of another open project.

To remove saved review status, delete **Reviewed file marks** from the owning project. If API traffic recording was enabled, delete the IDE-wide **LLM API traffic log** and **Decisions API traffic log** to remove the recorded requests and responses.

Entry points for further exploration:

- [StorageConfigurable.kt](../src/main/kotlin/dev/insight/storage/ui/StorageConfigurable.kt) — action and settings page
- [IdeStoredDataManager.kt](../src/main/kotlin/dev/insight/storage/IdeStoredDataManager.kt) — storage management
- [StorageContributor.kt](../src/main/kotlin/dev/insight/storage/StorageContributor.kt) — feature contributions
