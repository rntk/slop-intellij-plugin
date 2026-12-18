package dev.insight.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class SandboxPathsTest {
    private fun rejected(
        input: String,
        root: String = "/home/me/project",
        caseSensitive: Boolean = true,
    ): String = assertThrows(ToolInputException::class.java) { SandboxPaths.relativize(input, root, caseSensitive) }.message!!

    @Test
    fun `relative and absolute paths inside the project normalize to project-relative form`() {
        val root = "/home/me/project"
        assertEquals("src/App.kt", SandboxPaths.relativize("src/App.kt", root))
        assertEquals("src/App.kt", SandboxPaths.relativize("./src//./App.kt", root))
        assertEquals("src/App.kt", SandboxPaths.relativize("src\\App.kt", root))
        assertEquals("src/App.kt", SandboxPaths.relativize("/home/me/project/src/App.kt", root))
        assertEquals("", SandboxPaths.relativize("/home/me/project", root))
        assertEquals("", SandboxPaths.relativize(".", root))
        assertEquals("src", SandboxPaths.relativize("C:\\Work\\App\\src", "C:/Work/App"))
        assertEquals("", SandboxPaths.relativize("c:/work/app", "C:/Work/App", caseSensitive = false))
        assertEquals("src", SandboxPaths.relativize("c:/work/app/src", "C:/Work/App", caseSensitive = false))
    }

    @Test
    fun `paths that could leave the project are rejected`() {
        assertTrue(rejected("../secret").contains(".."))
        assertTrue(rejected("src/../../etc/passwd").contains(".."))
        assertTrue(rejected("..\\..\\Windows").contains(".."))
        assertTrue(rejected("/home/me/project/../other/file").contains(".."))
        assertTrue(rejected("/etc/passwd").contains("outside"))
        assertTrue(rejected("/home/me/project-other/file").contains("outside"))
        assertTrue(rejected("/home/me/.ssh/id_rsa").contains("outside"))
        assertTrue(rejected("//server/share/file").contains("outside"))
        assertTrue(rejected("C:/Windows/win.ini").contains("outside"))
        assertTrue(rejected("c:/work/app/src", root = "C:/Work/App").contains("outside"))
        assertTrue(rejected("~/.ssh/id_rsa").contains("Home-relative"))
        assertTrue(rejected("~root/.bashrc").contains("Home-relative"))
        assertTrue(rejected("file:///etc/passwd").contains("URLs"))
        assertTrue(rejected("jar:///lib.jar!/a").contains("URLs"))
        assertTrue(rejected("src/App.kt\u0000.txt").contains("control"))
        assertTrue(rejected("src/\nApp.kt").contains("control"))
        assertTrue(rejected("a/".repeat(SandboxPaths.MAX_PATH_LENGTH)).contains("too long"))
    }

    @Test
    fun `secrets and tool metadata are withheld by name anywhere in the path`() {
        val withheld =
            listOf(
                ".env",
                ".env.production",
                "config/.envrc",
                ".ssh/config",
                "deploy/.aws/config",
                ".git/config",
                ".idea/workspace.xml",
                "certs/server.PEM",
                "signing.key",
                "keys/id_ed25519.pub",
                "id_rsa",
                ".netrc",
                "app/.npmrc",
                ".git-credentials",
                "release.jks",
                "store.p12",
                "infra/prod.tfstate",
                "vars.tfvars",
                ".aws/credentials",
                "etc/shadow",
                ".docker/config.json",
            )
        for (path in withheld) assertEquals(path, SandboxPaths.SENSITIVE, SandboxPaths.nameDenial(path))
        for (path in listOf("src/Keyboard.kt", "src/EnvConfig.kt", "docs/keys.md", "src/main/kotlin/SecretService.kt", "git/notes.txt")) {
            assertNull(path, SandboxPaths.nameDenial(path))
        }
        assertEquals(SandboxPaths.PRIVATE, SandboxPaths.nameDenial(".insight/canvas-sessions/s.json"))
    }

    @Test
    fun `credential file names do not withhold directories that share them`() {
        val available =
            listOf(
                "src/main/kotlin/com/acme/auth/credentials/LoginForm.kt",
                "ui/shadow/ShadowPainter.kt",
                "net/known_hosts/Parser.kt",
                "tools/passwd/Hash.kt",
                "keys.pem/readme.md",
            )
        for (path in available) assertNull(path, SandboxPaths.nameDenial(path))
        for (directory in listOf("auth/credentials", "ui/shadow")) {
            assertNull(directory, SandboxPaths.nameDenial(directory, directory = true))
        }
        assertEquals(SandboxPaths.SENSITIVE, SandboxPaths.nameDenial("auth/credentials"))
        assertEquals(SandboxPaths.SENSITIVE, SandboxPaths.nameDenial("config/.env.d", directory = true))
        assertEquals(SandboxPaths.SENSITIVE, SandboxPaths.nameDenial(".env.d/config.txt"))
        assertEquals(SandboxPaths.SENSITIVE, SandboxPaths.nameDenial("deploy/.ssh", directory = true))
        assertEquals(SandboxPaths.SENSITIVE, SandboxPaths.nameDenial(".git/hooks/pre-commit"))
    }

    @Test
    fun `broad project directories expose nothing`() {
        val home = Path.of("/home/me")
        assertTrue(SandboxPaths.rootDenial(Path.of("/"), home)!!.contains("filesystem root"))
        assertTrue(SandboxPaths.rootDenial(home, home)!!.contains("home directory"))
        assertTrue(SandboxPaths.rootDenial(Path.of("/home"), home)!!.contains("home directory"))
        assertTrue(SandboxPaths.rootDenial(Path.of("/home/me/.ssh"), home)!!.contains("credentials"))
        assertTrue(SandboxPaths.rootDenial(Path.of("/home/me/.aws/project"), home)!!.contains("credentials"))
        assertNull(SandboxPaths.rootDenial(Path.of("/home/me/project"), home))
        assertNull(SandboxPaths.rootDenial(Path.of("/srv/project"), null))
    }

    @Test
    fun `real paths follow symlinks and must stay inside the project`() {
        val base = Files.createTempDirectory("sandbox-paths")
        try {
            val project = Files.createDirectories(base.resolve("project"))
            val outside = Files.createDirectories(base.resolve("outside"))
            val secret = Files.writeString(outside.resolve("secret.txt"), "secret")
            val source = Files.writeString(Files.createDirectories(project.resolve("src")).resolve("App.kt"), "app")
            val key = Files.writeString(Files.createDirectories(project.resolve("keys")).resolve("id_rsa"), "key")
            Files.createSymbolicLink(project.resolve("leak"), secret)
            Files.createSymbolicLink(project.resolve("leak-dir"), outside)
            Files.createSymbolicLink(project.resolve("relative-leak"), Path.of("../outside/secret.txt"))
            Files.createSymbolicLink(project.resolve("alias.kt"), source)
            Files.createSymbolicLink(project.resolve("key-alias"), key)
            Files.createSymbolicLink(project.resolve("dangling"), base.resolve("missing"))
            val realRoot = SandboxPaths.realRoot(project)!!

            assertNull(SandboxPaths.realPathDenial(realRoot, source))
            assertNull(SandboxPaths.realPathDenial(realRoot, project.resolve("alias.kt")))
            for (link in listOf("leak", "leak-dir/secret.txt", "relative-leak")) {
                assertEquals(link, SandboxPaths.OUTSIDE, SandboxPaths.realPathDenial(realRoot, project.resolve(link)))
            }
            assertEquals(SandboxPaths.SENSITIVE, SandboxPaths.realPathDenial(realRoot, project.resolve("key-alias")))
            assertTrue(SandboxPaths.realPathDenial(realRoot, project.resolve("dangling"))!!.contains("No project file"))

            // A project directory reached through a symlink still confines reads to its real location.
            val linkedProject = Files.createSymbolicLink(base.resolve("linked-project"), project)
            assertEquals(realRoot, SandboxPaths.realRoot(linkedProject))
            assertNull(SandboxPaths.realPathDenial(realRoot, linkedProject.resolve("src/App.kt")))
            assertEquals(SandboxPaths.OUTSIDE, SandboxPaths.realPathDenial(realRoot, linkedProject.resolve("leak")))
        } finally {
            base.toFile().deleteRecursively()
        }
    }
}
