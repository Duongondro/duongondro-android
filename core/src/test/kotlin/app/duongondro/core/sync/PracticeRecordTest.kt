package app.duongondro.core.sync

import app.duongondro.core.crypto.E2EE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID

class PracticeRecordTest {
    private val seed = PracticeRecord.Seed(days = 44, lastDay = "2026-10-04", longest = 61, tz = "Europe/Warsaw")

    /** The original phone: onboarding count and streak, a target changed before 0.6. */
    private val original = PracticeRecord(practice = "short-refuge", openingCount = 80_000, order = 0, seed = seed, target = 11_111, updatedAt = 10)

    /** A phone restored later: defaults, nothing from onboarding. */
    private val restored = PracticeRecord(practice = "short-refuge", order = 3, target = 11_111, updatedAt = 20)

    private fun mergedBothWays(a: PracticeRecord, b: PracticeRecord): PracticeRecord {
        val ab = PracticeRecords.merge(a, b).content
        val ba = PracticeRecords.merge(b, a).content
        assertEquals("the merge must not depend on which side is local", ab, ba)
        return ab
    }

    @Test
    fun restoredPhoneTakesTheOnboardingCountAndStreak() {
        val m = mergedBothWays(original, restored)
        assertEquals(80_000, m.openingCount)
        assertEquals(seed, m.seed)
        // Between two carried-over states, the phone that onboarded with counts wins the settings.
        assertEquals(0, m.order)
    }

    @Test
    fun aChangeByHandWinsTheSettingsButNeverDropsTheCount() {
        val edited = restored.copy(target = 10_000, settingsAt = 1_791_000_000_000)
        val m = mergedBothWays(original, edited)
        assertEquals(10_000, m.target)
        assertEquals(3, m.order)
        assertEquals(80_000, m.openingCount)
        assertEquals(seed, m.seed)
    }

    @Test
    fun theLaterSeedWins() {
        val older = seed.copy(lastDay = "2026-09-01", days = 100)
        assertEquals(seed, PracticeRecords.laterSeed(older, seed))
        assertEquals(seed, PracticeRecords.laterSeed(seed, older))
        assertEquals(seed, PracticeRecords.laterSeed(null, seed))
        assertNull(PracticeRecords.laterSeed(null, null))
    }

    @Test
    fun mergingIsIdempotent() {
        val m = mergedBothWays(original, restored)
        assertEquals(m, mergedBothWays(m, original.copy(updatedAt = 0)))
        assertEquals(m, mergedBothWays(m, restored.copy(updatedAt = 0)))
    }

    @Test
    fun jsonHasSortedKeysAndOmitsAbsentFields() {
        val json = PracticeRecord(practice = "16th-karmapa", streakOnly = true, updatedAt = 5).encoded().decodeToString()
        assertEquals("""{"archived":false,"kind":"practice","openingCount":0,"order":0,"practice":"16th-karmapa","settingsAt":0,"streakOnly":true,"updatedAt":5}""", json)
    }

    @Test
    fun opensAsAPracticeAndOldReadersRefuseIt() {
        val user = UUID.randomUUID()
        val key = E2EE.randomBytes(32)
        val id = PracticeRecords.id(E2EE.randomBytes(32), user, "refuge")
        val at = Instant.ofEpochMilli(1_791_180_000_123)
        val record = original.copy(practice = "refuge", updatedAt = at.syncMillis())
        val log = SessionSync.seal(record, id, key, user, 1)
        val opened = SessionSync.open(id, log.sealed, 1, at, user) { key }
        assertEquals(SessionSync.Opened.Practice(id, record), opened)
        // What a 0.5 reader does: no count, so it is no session.
        val json = E2EE.openSession(E2EE.sealKey(key, user), id, user, 1, log.sealed)
        assertNull(SealedSession.decode(json).record(id))
        // A replay under another outer time is refused, as for sessions.
        assertEquals(SessionSync.Opened.Refused, SessionSync.open(id, log.sealed, 1, at.plusMillis(1), user) { key })
        assertTrue(id.version() == 7)
    }
}
