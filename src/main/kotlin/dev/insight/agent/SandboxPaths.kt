package dev.insight.agent

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform-free path rules behind [ProjectSandbox]: parsing model-supplied paths, recognising secrets and tool metadata
 * by name, and checking that a real (symlink-resolved) path stays inside the project directory.
 */
object SandboxPaths {
    const val MAX_PATH_LENGTH = 1024

    const val OUTSIDE = "That path is outside the project directory and is not available."
    const val SENSITIVE =
        "That path looks like credentials, keys, or VCS/IDE metadata and is not available as project context."
    const val PRIVATE = "That path contains private Insight data and is not available as project context."

    /** Directories whose whole subtree holds secrets or tool state rather than project source. */
    private val sensitiveDirectories =
        setOf(
            ".ssh",
            ".gnupg",
            ".gpg",
            ".aws",
            ".azure",
            ".gcloud",
            ".kube",
            ".docker",
            ".password-store",
            ".git",
            ".hg",
            ".svn",
            ".bzr",
            ".idea",
            ".terraform",
        )

    private val sensitiveFiles =
        setOf(
            ".netrc",
            "_netrc",
            ".npmrc",
            ".yarnrc",
            ".pypirc",
            ".git-credentials",
            ".pgpass",
            ".htpasswd",
            ".dockercfg",
            ".vault-token",
            ".boto",
            ".s3cfg",
            "credentials",
            "credentials.json",
            "known_hosts",
            "authorized_keys",
            "passwd",
            "shadow",
            "gshadow",
            "master.passwd",
        )

    private val sensitivePrefixes = listOf(".env", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519")

    private val sensitiveExtensions =
        listOf(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx", ".ppk", ".gpg", ".tfstate", ".tfvars")

    private val driveLetter = Regex("^[A-Za-z]:(/|$)")

    /**
     * The normalized path under [root] that a model-supplied [input] names: relative to the project directory, or
     * absolute inside it. Empty for the root itself. Rejects anything that could leave the project directory.
     */
    fun relativize(
        input: String,
        root: String,
        caseSensitive: Boolean = true,
    ): String {
        if (input.length > MAX_PATH_LENGTH) throw ToolInputException("Path is too long.")
        if (input.any { it < ' ' || it == '\u007f' }) throw ToolInputException("Path must not contain control characters.")
        val path = input.trim().replace('\\', '/')
        if (path.startsWith("~")) throw ToolInputException("Home-relative paths are not available; use a project-relative path.")
        if ("://" in path || path.startsWith("file:", ignoreCase = true)) {
            throw ToolInputException("URLs are not available; use a project-relative path.")
        }
        val rootPath = root.replace('\\', '/').trimEnd('/')
        val local =
            if (path.startsWith("/") || driveLetter.containsMatchIn(path)) {
                val under = path.equals(rootPath, ignoreCase = !caseSensitive) || path.startsWith("$rootPath/", ignoreCase = !caseSensitive)
                if (!under || rootPath.isEmpty()) throw ToolInputException(OUTSIDE)
                path.substring(rootPath.length)
            } else {
                path
            }
        val segments = local.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) throw ToolInputException("Path must not contain '..': $input")
        return segments.joinToString("/")
    }

    /**
     * Why the project-relative [path] is withheld from the model by name, or null when it is ordinary content. Directory
     * names (`.git`, `.ssh`, ...) withhold their whole subtree from any segment; file names (`credentials`, `*.pem`, ...)
     * apply only to the last segment of a file, so a package such as `auth/credentials/` and its sources stay available.
     */
    fun nameDenial(
        path: String,
        directory: Boolean = false,
    ): String? {
        val segments = path.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        if (ProjectDataPaths.isInternal(segments.joinToString("/"))) return PRIVATE
        val sensitive = segments.any(::isSensitiveDirectory) || !directory && isSensitiveFileName(segments.last())
        return SENSITIVE.takeIf { sensitive }
    }

    /** A directory whose subtree holds secrets or tool state; `.env*` directories (such as `.env.d/`) hold environment config. */
    private fun isSensitiveDirectory(segment: String): Boolean {
        val name = segment.lowercase()
        return name in sensitiveDirectories || name.startsWith(".env")
    }

    private fun isSensitiveFileName(segment: String): Boolean {
        val name = segment.lowercase()
        return name in sensitiveFiles ||
            sensitivePrefixes.any { name.startsWith(it) } ||
            sensitiveExtensions.any { name.endsWith(it) }
    }

    /**
     * Why a project directory at [realRoot] (already symlink-resolved) is too broad to expose, or null. A project opened
     * at the filesystem root, the home directory or one of its ancestors, or inside a secrets folder would put every
     * credential on the machine in scope.
     */
    fun rootDenial(
        realRoot: Path,
        home: Path?,
    ): String? {
        val root = realRoot.normalize()
        if (root.parent == null) return "The project directory is a filesystem root; project files are not available to chat tools."
        if (home != null && home.normalize().startsWith(root)) {
            return "The project directory contains the home directory; project files are not available to chat tools."
        }
        if (root.any { it.toString().lowercase() in sensitiveDirectories }) {
            return "The project directory is inside a credentials or metadata folder; project files are not available to chat tools."
        }
        return null
    }

    /**
     * Resolves [path] on disk, following every symlink, and returns why it is unavailable: it does not exist, its real
     * location leaves [realRoot], or the real location is sensitive by name. Null when the file may be read.
     */
    fun realPathDenial(
        realRoot: Path,
        path: Path,
    ): String? {
        val real =
            try {
                path.toRealPath()
            } catch (_: IOException) {
                return "No project file or directory at that path."
            } catch (_: SecurityException) {
                return OUTSIDE
            }
        if (!real.startsWith(realRoot)) return OUTSIDE
        return nameDenial(realRoot.relativize(real).toString(), Files.isDirectory(real))
    }

    /** The symlink-resolved project directory, or null when it does not exist on the local disk. */
    fun realRoot(root: Path): Path? =
        try {
            root.toRealPath()
        } catch (_: IOException) {
            null
        }
}
