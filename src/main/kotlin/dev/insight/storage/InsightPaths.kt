package dev.insight.storage

import com.intellij.openapi.application.PathManager
import java.nio.file.Path

/**
 * The one definition of where Insight Workbench keeps data on disk. Stores, storage contributors, the storage scanner and
 * cache pruning all resolve paths here, so a layout change is made once.
 *
 * - `<system>/insight/<location hash>/review-cache`, `.../deep-topics`, and `.../canvas-sessions` (plus other per-project data)
 * - `<system>/insight-enrichment/<location hash>.json` and `<location hash>-report.json`
 * - `<system>/insight-api/llm.jsonl` and `decisions.jsonl`
 * - `<project>/.insight/...`: the knowledge base, the default prompt library, and legacy project-local data
 */
internal object InsightPaths {
    const val PROJECTS_DIR = "insight"
    const val ENRICHMENT_DIR = "insight-enrichment"
    const val API_LOG_DIR = "insight-api"
    const val REVIEW_CACHE = "review-cache"
    const val DEEP_TOPICS = "deep-topics"
    const val CANVAS_SESSIONS = "canvas-sessions"

    /** The project-local directory; holds the knowledge base and prompt library, and formerly caches and sessions. */
    const val PROJECT_LOCAL_DIR = ".insight"
    const val KNOWLEDGE = "knowledge"
    const val PROMPT_LIBRARY = "prompt-library"
    const val LEGACY_BOARDS = "boards"
    const val LEGACY_DOT_REVIEW_CACHE = ".insight-review-cache"

    const val LLM_LOG = "llm.jsonl"
    const val DECISIONS_LOG = "decisions.jsonl"

    private const val JSON = ".json"
    private const val REPORT_SUFFIX = "-report"

    fun systemDir(): Path = Path.of(PathManager.getSystemPath())

    fun projectsRoot(systemDir: Path): Path = systemDir.resolve(PROJECTS_DIR)
    fun projectDir(systemDir: Path, hash: String): Path = projectsRoot(systemDir).resolve(hash)
    fun reviewCacheDir(systemDir: Path, hash: String): Path = projectDir(systemDir, hash).resolve(REVIEW_CACHE)
    fun deepTopicsDir(systemDir: Path, hash: String): Path = projectDir(systemDir, hash).resolve(DEEP_TOPICS)
    fun canvasSessionsDir(systemDir: Path, hash: String): Path = projectDir(systemDir, hash).resolve(CANVAS_SESSIONS)

    fun enrichmentRoot(systemDir: Path): Path = systemDir.resolve(ENRICHMENT_DIR)
    fun enrichmentCacheFile(systemDir: Path, hash: String): Path = enrichmentRoot(systemDir).resolve("$hash$JSON")
    fun enrichmentReportFile(systemDir: Path, hash: String): Path = enrichmentRoot(systemDir).resolve("$hash$REPORT_SUFFIX$JSON")

    /** The project location hash of an enrichment cache or report file name, or null for any other file name. */
    fun enrichmentProjectHash(fileName: String): String? {
        if (!fileName.endsWith(JSON)) return null
        return fileName.removeSuffix(JSON).removeSuffix(REPORT_SUFFIX).takeIf { it.isNotEmpty() }
    }

    fun apiLogDir(systemDir: Path): Path = systemDir.resolve(API_LOG_DIR)

    fun projectLocalDir(projectRoot: Path): Path = projectRoot.resolve(PROJECT_LOCAL_DIR)
    fun legacyReviewCacheDir(projectRoot: Path): Path = projectLocalDir(projectRoot).resolve(REVIEW_CACHE)
    fun legacyDotReviewCacheDir(projectRoot: Path): Path = projectRoot.resolve(LEGACY_DOT_REVIEW_CACHE)
    fun legacyCanvasSessionsDir(projectRoot: Path): Path = projectLocalDir(projectRoot).resolve(CANVAS_SESSIONS)
    fun legacyBoardsDir(projectRoot: Path): Path = projectLocalDir(projectRoot).resolve(LEGACY_BOARDS)
    fun defaultPromptLibrary(projectRoot: Path): Path = projectLocalDir(projectRoot).resolve(PROMPT_LIBRARY)

    /** True for a directory named [PROJECT_LOCAL_DIR], which cleanup removes once it is empty. */
    fun isProjectLocalDir(path: Path?): Boolean = path?.fileName?.toString() == PROJECT_LOCAL_DIR
}
