package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Test

class SideDeclarationsTest {
    @Test fun `headers skip annotations and stop at bodies without splitting parameter defaults`() {
        assertEquals("fun f(a: Int = 1): String", declarationHeader("@Suppress(\"x\")\nfun f(a: Int = 1): String {\n  return \"\"\n}"))
        assertEquals("fun g()", declarationHeader("fun g() = 42"))
        assertEquals("def run(self, x):", declarationHeader("@decorator\ndef run(self, x):\n    pass"))
        assertEquals("public void go(List<String> xs)", declarationHeader("@Override\npublic void go(List<String> xs) { }"))
        assertEquals("fun h(a: Int)", declarationHeader("fun h(a: Int) { a == 1 }"))
        assertEquals("fun k(): Boolean", declarationHeader("fun k(): Boolean =\n    x >= 1"))
    }
}
