# Diffs wall flow

The Diffs wall lets readers explore changed files together on a pannable, zoomable canvas or as a continuous document. It connects diffs with summaries, viewed status, scoped chats, and other review views.

Links in summaries and chats help readers navigate to related files and code on the wall or in the editor. The wall shares canvas and chat mechanics with Code Review's Code wall, which shows source blocks of the selected scope instead of diffs.

Entry points for further exploration:

- [review/wall](../src/main/kotlin/dev/insight/review/wall/) — shared wall canvas and interactions
- [DiffsWallView.kt](../src/main/kotlin/dev/insight/diff/DiffsWallView.kt) — diff wall and navigation
- [CodeWallView.kt](../src/main/kotlin/dev/insight/codereview/CodeWallView.kt) — Code Review's Code wall
