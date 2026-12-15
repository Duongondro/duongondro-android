package app.duongondro.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test fun normalizesReleaseTags() {
        assertEquals("0.7", UpdateChecker.normalizeTag("v0.7"))
        assertEquals("0.6.1", UpdateChecker.normalizeTag("0.6.1"))
        assertEquals("1.2.3", UpdateChecker.normalizeTag(" V1.2.3 "))
        assertNull(UpdateChecker.normalizeTag("v0.7-beta"))
        assertNull(UpdateChecker.normalizeTag(""))
    }

    @Test fun comparesSemanticVersions() {
        assertTrue(UpdateChecker.isNewer("0.7", "0.6.1"))
        assertTrue(UpdateChecker.isNewer("0.6.2", "0.6.1"))
        assertTrue(UpdateChecker.isNewer("1.0", "0.9.9"))
        assertFalse(UpdateChecker.isNewer("0.6.1", "0.6.1"))
        assertFalse(UpdateChecker.isNewer("0.6", "0.6.1"))
        assertFalse(UpdateChecker.isNewer("0.6.0", "0.6"))
    }

    @Test fun respectsDismissedVersionUntilNewerReleaseShips() {
        assertEquals("0.7", UpdateChecker.visibleUpdate("0.6.1", "v0.7", dismissed = null))
        assertNull(UpdateChecker.visibleUpdate("0.6.1", "v0.7", dismissed = "0.7"))
        assertEquals("0.7.1", UpdateChecker.visibleUpdate("0.6.1", "v0.7.1", dismissed = "0.7"))
        assertNull(UpdateChecker.visibleUpdate("0.7", "v0.7", dismissed = null))
    }
}
