package dev.insight.review.safety

import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SafetyTriageStoreTest {
    @Test fun dismissalsSurviveAStateRoundTripAndReopen() {
        val store = SafetyTriageStore()
        store.dismiss(listOf("a", "b:1", ""), "  false positive  ", atMillis = 5)
        store.dismiss(listOf("c"), " ", atMillis = 9)

        val xml = XmlSerializer.serialize(store.state)
        val loaded = SafetyTriageStore()
        loaded.loadState(XmlSerializer.deserialize(xml, SafetyTriageStore.SavedState::class.java))

        assertEquals(SafetyDismissal("false positive", 5), loaded.lookup("b:1"))
        assertEquals(SafetyDismissal(null, 9), loaded.lookup("c"))
        assertEquals(store.dismissals(), loaded.dismissals())
        assertEquals(SafetyTriageStore.Summary(3, 2, 9), loaded.summary())

        loaded.reopen(listOf("a", "unknown"))
        assertNull(loaded.lookup("a"))
        assertEquals(2, loaded.summary().dismissed)
        loaded.clear()
        assertEquals(SafetyTriageStore.Summary(0, 0, null), loaded.summary())
    }
}
