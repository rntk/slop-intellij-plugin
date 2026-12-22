package dev.insight.storage

import com.intellij.openapi.project.Project
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path

class OtherProjectsStorageDeleteTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun write(path: Path) {
        Files.createDirectories(path.parent)
        Files.write(path, ByteArray(3))
    }

    private fun scan(systemDir: Path) = scanOtherProjectsDiskData(systemDir, null, emptyMap())

    private fun delete(
        item: StoredDataItem,
        systemDir: Path,
        open: Project? = null,
    ) = runBlockingWithTimeout { item.delete!!.delete(StorageContext(null, systemDir, emptyMap()) { open }) }

    @Test
    fun `saved sessions and extra data of a closed project are deleted with the emptied folder`() {
        val systemDir = temp.root.toPath()
        val projectDir = InsightPaths.projectDir(systemDir, "gone")
        write(InsightPaths.canvasSessionsDir(systemDir, "gone").resolve("s.json"))
        write(projectDir.resolve("notes/n.txt"))
        val items = scan(systemDir)
        val sessions = items.single { it.id == "other-project-sessions:gone" }
        val extra = items.single { it.id == "other-project-extra:gone:notes" }

        delete(sessions, systemDir)
        assertFalse(Files.exists(InsightPaths.canvasSessionsDir(systemDir, "gone")))
        assertTrue(Files.exists(projectDir.resolve("notes/n.txt")))

        delete(extra, systemDir)
        assertFalse(Files.exists(projectDir))
    }

    @Test
    fun `sessions of a project opened since the scan are kept`() {
        val systemDir = temp.root.toPath()
        val session = InsightPaths.canvasSessionsDir(systemDir, "opened").resolve("s.json")
        write(session)
        val item = scan(systemDir).single()
        // Only the presence of an open project matters; none of its members are read.
        val open =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { _, method, _ ->
                error("Unexpected ${method.name}")
            } as Project

        val failure = assertThrows(IOException::class.java) { delete(item, systemDir, open) }

        assertEquals(dev.insight.InsightBundle.message("storage.other.sessions.description.open"), failure.message)
        assertTrue(Files.exists(session))
    }
}
