package dev.insight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory

class BuildRangeTest {
    @Test fun `effective plugin descriptor declares open-ended compatibility from build 252`() {
        // The test classpath serves the patched descriptor that the IDE reads.
        val url = requireNotNull(javaClass.getResource("/META-INF/plugin.xml")) { "missing /META-INF/plugin.xml" }
        url.openStream().use { stream ->
            val root = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder().parse(stream).documentElement
            val versions = root.getElementsByTagName("idea-version")
            assertEquals("expected a single idea-version in the effective descriptor", 1, versions.length)
            val ideaVersion = versions.item(0) as org.w3c.dom.Element
            assertEquals("252", ideaVersion.getAttribute("since-build"))
            assertFalse("expected no until-build attribute", ideaVersion.hasAttribute("until-build"))
        }
    }
}
