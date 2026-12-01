package dev.insight

import dev.insight.callgraph.CallGraphLanguageSupport
import dev.insight.callgraph.DiffBaseProvider
import dev.insight.context.ContextAction
import dev.insight.diff.ReviewDiffProvider
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.util.Locale
import java.util.ResourceBundle
import javax.xml.parsers.DocumentBuilderFactory

class PluginDescriptorTest {
    @Test fun `settings and action labels resolve from their declared resource bundles`() {
        val descriptor = loadDescriptor("plugin.xml")
        val configurable = childElements(descriptor).filter { it.tagName == "extensions" }
            .flatMap { childElements(it) }.single { it.tagName == "applicationConfigurable" }
        val settingsBundle = ResourceBundle.getBundle(configurable.getAttribute("bundle"), Locale.ROOT)
        assertFalse(configurable.hasAttribute("displayName"))
        assertEquals("Insight Chat", settingsBundle.getString(configurable.getAttribute("key")))

        val actions = childElements(descriptor).single { it.tagName == "actions" }
        val bundleName = childElements(descriptor).single { it.tagName == "resource-bundle" }.textContent.trim()
        val pluginBundle = ResourceBundle.getBundle(bundleName, Locale.ROOT)
        val actionBundle = ResourceBundle.getBundle(actions.getAttribute("resource-bundle").ifBlank { bundleName }, Locale.ROOT)
        for (action in descendants(actions).filter { it.tagName == "action" }) {
            val id = action.getAttribute("id")
            for (attribute in listOf("text", "description")) {
                assertFalse("$id must use its resource bundle for $attribute", action.hasAttribute(attribute))
                assertTrue("$id has an empty $attribute", actionBundle.getString("action.$id.$attribute").isNotBlank())
            }
        }
        for (group in descendants(actions).filter { it.tagName == "group" }) {
            val id = group.getAttribute("id")
            assertFalse("$id must use its resource bundle for text", group.hasAttribute("text"))
            assertTrue("$id has an empty text", actionBundle.getString("group.$id.text").isNotBlank())
        }
        for (window in descendants(descriptor).filter { it.tagName == "toolWindow" }) {
            val id = window.getAttribute("id")
            val key = "toolwindow.stripe.${id.replace(' ', '_')}"
            assertTrue("$id has an empty stripe title", pluginBundle.getString(key).isNotBlank())
        }
        for (group in descendants(descriptor).filter { it.tagName == "notificationGroup" }) {
            val bundle = ResourceBundle.getBundle(group.getAttribute("bundle").ifBlank { bundleName }, Locale.ROOT)
            val id = group.getAttribute("id")
            assertTrue("$id has an empty display name", bundle.getString(group.getAttribute("key")).isNotBlank())
        }
        assertEquals("Open Prompt Constructor", actionBundle.getString("action.Insight.OpenPromptConstructor.text"))
    }

    @Test fun `prompt constructor has a separate tool window and Tools menu entry`() {
        val descriptor = loadDescriptor("plugin.xml")
        val window = childElements(descriptor).filter { it.tagName == "extensions" }
            .flatMap { childElements(it) }.single { it.tagName == "toolWindow" && it.getAttribute("id") == "Prompt Constructor" }
        assertEquals("dev.insight.prompts.PromptConstructorToolWindowFactory", window.getAttribute("factoryClass"))
        val action = descendants(descriptor).single { it.getAttribute("id") == "Insight.OpenPromptConstructor" }
        assertEquals("dev.insight.prompts.OpenPromptConstructorAction", action.getAttribute("class"))
        val group = descendants(descriptor).single { it.getAttribute("id") == "Insight.ToolsMenu" }
        assertEquals("ToolsMenu", childElements(group).single { it.tagName == "add-to-group" }.getAttribute("group-id"))
        assertEquals("Insight.ToolsMenu", childElements(action).single().getAttribute("group-id"))
    }

    @Test fun `descriptor files and classes resolve`() {
        val descriptor = loadDescriptor("plugin.xml")
        val pluginId = childElements(descriptor).single { it.tagName == "id" }.textContent.trim()
        val optionalDescriptors = childElements(descriptor)
            .filter { it.tagName == "depends" && it.hasAttribute("config-file") }
            .map {
                val file = it.getAttribute("config-file")
                assertEquals("$file must belong to an optional dependency", "true", it.getAttribute("optional"))
                assertTrue("$file must use the plugin ID prefix", file.startsWith("$pluginId-"))
                file to loadDescriptor(file)
            }

        for ((file, root) in sequenceOf("plugin.xml" to descriptor) + optionalDescriptors) {
            for (element in descendants(root)) {
                for (attribute in listOf("implementation", "factoryClass", "class", "instance", "interface")) {
                    if (!element.hasAttribute(attribute)) continue
                    val name = element.getAttribute(attribute)
                    try {
                        Class.forName(name, false, javaClass.classLoader)
                    } catch (error: ClassNotFoundException) {
                        throw AssertionError("$file <${element.tagName}> $attribute references missing class $name", error)
                    } catch (error: LinkageError) {
                        throw AssertionError("$file <${element.tagName}> $attribute cannot link class $name", error)
                    }
                }
            }
        }
    }

    @Test fun `extension point names and interfaces match their Kotlin declarations`() {
        val points = descendants(loadDescriptor("plugin.xml")).filter { it.tagName == "extensionPoint" }.toList()
        val declared = points.associate { it.getAttribute("qualifiedName") to it.getAttribute("interface") }
        assertEquals(points.size, declared.size)
        assertEquals(
            mapOf(
                CallGraphLanguageSupport.EP_NAME.name to CallGraphLanguageSupport::class.java.name,
                ErrorHandlingLanguageSupport.EP_NAME.name to ErrorHandlingLanguageSupport::class.java.name,
                DiffBaseProvider.EP_NAME.name to DiffBaseProvider::class.java.name,
                ContextAction.EP_NAME.name to ContextAction::class.java.name,
                ReviewDiffProvider.EP_NAME.name to ReviewDiffProvider::class.java.name,
            ),
            declared,
        )
    }

    private fun loadDescriptor(name: String): Element =
        requireNotNull(javaClass.getResource("/META-INF/$name")) { "missing /META-INF/$name" }
            .openStream().use { stream ->
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = false
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }.newDocumentBuilder().parse(stream)
            }.documentElement

    private fun childElements(element: Element): Sequence<Element> =
        (0 until element.childNodes.length).asSequence()
            .map { element.childNodes.item(it) }
            .filterIsInstance<Element>()

    private fun descendants(element: Element): Sequence<Element> =
        childElements(element).flatMap { sequenceOf(it) + descendants(it) }

    /** All `supportsKotlinPluginMode` declarations, each paired with its descriptor file name. */
    private fun kotlinModeDeclarations(): List<Pair<String, Element>> =
        listOf("plugin.xml", "dev.insight.workbench-call-graph-kotlin.xml", "dev.insight.workbench-call-graph-java.xml").flatMap { name ->
            childElements(loadDescriptor(name))
                .filter { it.tagName == "extensions" && it.getAttribute("defaultExtensionNs") == "org.jetbrains.kotlin" }
                .flatMap { childElements(it) }
                .filter { it.tagName == "supportsKotlinPluginMode" }
                .map { name to it }
        }

    @Test fun `kotlin plugin mode is declared once in the main plugin descriptor`() {
        val declarations = kotlinModeDeclarations()
        assertEquals(
            "expected a single supportsKotlinPluginMode declaration, found in: ${declarations.map { it.first }}",
            1,
            declarations.size,
        )
        val (file, element) = declarations.single()
        assertEquals("plugin.xml", file)
        assertEquals("true", element.getAttribute("supportsK2"))
    }

    /** The plugin must still load without Git, so Git code is only registered through the optional descriptor. */
    @Test fun `git integration for the diff is optional`() {
        val git = childElements(loadDescriptor("plugin.xml")).single { it.tagName == "depends" && it.textContent.trim() == "Git4Idea" }
        assertEquals("true", git.getAttribute("optional"))
        assertEquals("dev.insight.workbench-diff-git.xml", git.getAttribute("config-file"))
        val providers = childElements(loadDescriptor("dev.insight.workbench-diff-git.xml"))
            .filter { it.tagName == "extensions" && it.getAttribute("defaultExtensionNs") == "dev.insight" }
            .flatMap { childElements(it) }.toList()
        assertEquals(listOf("diffBaseProvider", "reviewDiffProvider"), providers.map { it.tagName })
    }
}
