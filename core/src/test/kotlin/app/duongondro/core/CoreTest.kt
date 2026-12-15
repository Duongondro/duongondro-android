package app.duongondro.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class CoreTest {
    private val ams = "Europe/Amsterdam"
    private fun t(s: String) = Instant.parse(s)
    private fun builtIn(id: String) = Catalogue.builtIn.first { it.id == id }

    @Test fun onlyThe8thKarmapaWaitsForNgondro() {
        val beginner = Catalogue.available(finishedNgondro = false).map { it.id }
        assertTrue("short-refuge" in beginner)
        assertTrue("ngöndro is open to everyone", listOf("refuge", "dorje-sempa", "mandala", "guru-yoga").all { it in beginner })
        assertTrue("16th-karmapa" in beginner)
        assertFalse("8th-karmapa" in beginner)
        val done = Catalogue.available(finishedNgondro = true).map { it.id }
        assertEquals(Catalogue.builtIn.map { it.id }, done)
    }

    /** duongondro-android#25: a phone signed in to an account skips the question; what it tracks counts. */
    @Test fun tracking8thKarmapaCountsAsFinishedNgondro() {
        assertTrue("8th-karmapa" in Catalogue.available(false, listOf("8th-karmapa")).map { it.id })
        assertFalse("a ngöndro part does not", "8th-karmapa" in Catalogue.available(false, listOf("guru-yoga")).map { it.id })
    }

    @Test fun karmapaMeditationsStartStreakOnly() {
        val byId = Catalogue.builtIn.associateBy { it.id }
        assertFalse("short refuge is always counted", byId.getValue("short-refuge").streakOnlyAllowed)
        assertTrue(byId.getValue("16th-karmapa").streakOnlyByDefault)
        assertNull(byId.getValue("16th-karmapa").target)
        assertTrue(byId.getValue("8th-karmapa").streakOnlyByDefault)
        assertFalse(byId.getValue("chenrezig").streakOnlyByDefault)
        assertFalse(byId.getValue("dorje-sempa").streakOnlyByDefault)
    }

    @Test fun ngondroIsNeverStreakOnly() {
        assertFalse(Practice("x", "X", null, PracticeGroup.Ngondro, 111_111, true).streakOnlyAllowed)
        assertFalse(TrackedPractice(builtIn("dorje-sempa"), true).streakOnly)
        assertTrue(TrackedPractice(builtIn("chenrezig"), true).streakOnly)
        assertNull(TrackedPractice(builtIn("chenrezig"), true).rounds(emptyList()))
    }


    @Test fun rounds() {
        val r = RoundProgress.of(4 * 111_111 + 35_556, 111_111)
        assertEquals(5, r.round)
        assertEquals(35_556, r.inRound)
    }

    @Test fun malaOverride() {
        assertEquals(100, Practice("x", "X", null, PracticeGroup.AnyTime, null, true, malaSize = 100).effectiveMalaSize(108))
    }

    @Test fun pendingLogWindow() {
        val t0 = Instant.EPOCH
        var p = PendingLog.open("dorje-sempa", 108, t0)
        assertFalse(p.isDue(t0.plusSeconds(4)))
        p = p.add(108, t0.plusSeconds(4))
        assertEquals(216, p.amount)
        assertFalse(p.isDue(t0.plusSeconds(8)))
        assertTrue(p.isDue(t0.plusSeconds(9)))
    }

    @Test fun pendingLogKeepsItsSessionAndEstimatesTheStart() {
        val t0 = Instant.ofEpochSecond(1_790_000_000)
        val opened = PendingLog.open("dorje-sempa", 108, t0)
        val extended = opened.add(108, t0.plusSeconds(3))
        assertEquals("one row, extended in place", opened.sessionId, extended.sessionId)
        assertTrue(extended.sessionId.isV7)
        val s = extended.session(ZoneId.of(ams), listOf(Duration.ofMinutes(20)))
        assertEquals(extended.sessionId, s.id)
        assertEquals(216, s.amount)
        assertEquals(t0, s.loggedAt)
        assertEquals(t0.minusSeconds(1200), s.startedAt)
        assertFalse(s.startExact)
    }

    @Test fun aPendingRowFoundOnLaunchIsOverOnceItsWindowPassed() {
        val now = Instant.ofEpochSecond(1_790_000_000)
        assertTrue(PendingLog.isOver(now, now))
        assertTrue(PendingLog.isOver(now.minusSeconds(60), now))
        assertFalse(PendingLog.isOver(now.plusSeconds(2), now))
        assertTrue("a clock moved back cannot keep it pending", PendingLog.isOver(now.plusSeconds(60), now))
    }

    @Test fun startEstimate() {
        val logged = Instant.ofEpochSecond(10_000)
        assertEquals(logged.minusSeconds(3600), SessionStart.estimate(logged, null, emptyList()))
        val lengths = listOf(600L, 1800L, 1200L).map(Duration::ofSeconds)
        assertEquals(logged.minusSeconds(1200), SessionStart.estimate(logged, null, lengths))
    }

    @Test fun dayIsTheStartsLocalDate() {
        val s = Session(practiceId = "dorje-sempa", amount = 108, startedAt = t("2026-10-04T21:30:00Z"),
            startExact = true, zoneId = ams, loggedAt = t("2026-10-04T22:30:00Z"))
        assertEquals("2026-10-04", s.day.toString())
    }

    /** A session logged at [logged] (Amsterdam, CEST in October: UTC+2) with the default one-hour estimate. */
    private fun loggedAt(logged: String, practice: String = "dorje-sempa"): Session {
        val at = java.time.LocalDateTime.parse(logged).atZone(ZoneId.of(ams)).toInstant()
        return Session(practiceId = practice, amount = 108, startedAt = at.minus(Duration.ofHours(1)),
            startExact = false, zoneId = ams, loggedAt = at)
    }

    private fun settle(s: Session, vararg earlier: Session) = AfterMidnight.settle(s, earlier.toList())

    @Test fun beforeTwoCountsForTheDayBeforeAndAsks() {
        // 01:30: the estimated start (00:30) is already the new date, which used to count for it silently.
        val r = settle(loggedAt("2026-10-05T01:30"))
        assertEquals("2026-10-04", r.day.toString())
        assertEquals("2026-10-04", r.sheet!!.countedFor.toString())
        assertEquals("2026-10-05", r.sheet?.alternative.toString())
        // 00:20, started before midnight: the same.
        assertEquals("2026-10-04", settle(loggedAt("2026-10-05T00:20")).sheet!!.countedFor.toString())
    }

    @Test fun laterSessionsOfTheNightFollowTheAnswer() {
        val first = loggedAt("2026-10-05T00:40")
        val kept = settle(loggedAt("2026-10-05T01:50", "mandala"), first.copy(chosenDay = LocalDate.parse("2026-10-04")))
        assertEquals("2026-10-04", kept.day.toString())
        assertNull("asked once a night", kept.sheet)
        val moved = settle(loggedAt("2026-10-05T01:50", "mandala"), first.copy(chosenDay = LocalDate.parse("2026-10-05")))
        assertEquals("2026-10-05", moved.day.toString())
        assertNull(moved.sheet)
    }

    @Test fun theNightRunsOnWithinFortyMinutes() {
        val night = loggedAt("2026-10-05T01:45").copy(chosenDay = LocalDate.parse("2026-10-04"))
        val late = loggedAt("2026-10-05T02:20")
        assertEquals("2026-10-04", settle(late, night).day.toString())
        assertNull(settle(late, night).sheet)
        // And so on down the chain.
        val later = loggedAt("2026-10-05T02:55")
        assertEquals("2026-10-04", settle(later, night, late.copy(chosenDay = LocalDate.parse("2026-10-04"))).day.toString())
        // A gap of 40 minutes or more ends the night.
        assertEquals("2026-10-05", settle(loggedAt("2026-10-05T02:25"), night.copy(loggedAt = t("2026-10-04T23:45:00Z"))).day.toString())
        // A night that was moved to the logging day does not run on into the day before.
        assertEquals("2026-10-05", settle(late, night.copy(chosenDay = LocalDate.parse("2026-10-05"))).day.toString())
    }

    @Test fun daytimeSessionsCountForTheirStart() {
        val r = settle(loggedAt("2026-10-05T10:00"))
        assertEquals("2026-10-05", r.day.toString())
        assertNull(r.sheet)
        // Logged 02:30, an hour after the last session: a new day.
        assertEquals("2026-10-05", settle(loggedAt("2026-10-05T02:30"), loggedAt("2026-10-05T01:30").copy(chosenDay = LocalDate.parse("2026-10-04"))).day.toString())
    }

    @Test fun exactStartsAndCorrectionsKeepTheirDay() {
        val exact = Session(practiceId = "x", amount = 1, startedAt = t("2026-10-04T23:10:00Z"), startExact = true, zoneId = ams, loggedAt = t("2026-10-04T23:40:00Z"))
        assertEquals("2026-10-05", settle(exact).day.toString())
        assertNull(settle(exact).sheet)
    }

    @Test fun lifetimeAndRoundsIncludeOpeningCount() {
        val ds = builtIn("dorje-sempa")
        val tracked = TrackedPractice(ds, openingCount = TrackedPractice.openingCount(5, 35_000, ds.target))
        val now = Instant.now()
        val sessions = listOf(
            Session(practiceId = "dorje-sempa", amount = 556, startedAt = now, startExact = true, zoneId = ams, loggedAt = now),
            Session(practiceId = "mandala", amount = 999, startedAt = now, startExact = true, zoneId = ams, loggedAt = now),
        )
        val r = tracked.rounds(sessions)!!
        assertEquals(5, r.round)
        assertEquals(35_556, r.inRound)
    }

    @Test fun openingCountClampsWithinALaterRound() {
        assertEquals(350_000, TrackedPractice.openingCount(1, 350_000, 111_111))
        assertEquals(2 * 111_111 - 1, TrackedPractice.openingCount(2, 350_000, 111_111))
        assertEquals(5, TrackedPractice.openingCount(0, 5, 111_111))
        assertEquals(5, TrackedPractice.openingCount(3, 5, null))
    }

    @Test fun headlineCountsAnyPractice() {
        val zone = ZoneId.of(ams)
        val a = Session(practiceId = "a", amount = 1, startedAt = t("2026-10-02T08:00:00Z"), startExact = true, zoneId = ams, loggedAt = t("2026-10-02T09:00:00Z"))
        val b = Session(practiceId = "b", amount = 1, startedAt = t("2026-10-03T08:00:00Z"), startExact = true, zoneId = ams, loggedAt = t("2026-10-03T09:00:00Z"))
        val now = t("2026-10-03T12:00:00Z")
        assertEquals(2, Streak.headline(listOf(a, b), emptyList(), now, zone).current)
        assertEquals(1, Streak.of("a", listOf(a, b), null, now, zone).current)
    }

    @Test fun seedCountsPrivatelyAndKeepsLongest() {
        val seed = StreakSeed("a", 40, 100, parseCivilDate("2026-10-02")!!, ams)
        val s = Session(practiceId = "a", amount = 1, startedAt = t("2026-10-03T08:00:00Z"), startExact = true, zoneId = ams, loggedAt = t("2026-10-03T09:00:00Z"))
        val r = Streak.of("a", listOf(s), seed, t("2026-10-03T12:00:00Z"), ZoneId.of(ams))
        assertEquals(41, r.current)
        assertEquals("public streaks count tracked days only", 1, r.currentTracked)
        assertEquals(100, r.longest)
    }

    @Test fun ngondroPracticesInsertInNaturalOrder() {
        fun byId(id: String) = Catalogue.builtIn.first { it.id == id }
        val existing = listOf(byId("short-refuge"), byId("dorje-sempa"), byId("chenrezig"))
        assertEquals(
            listOf("short-refuge", "refuge", "dorje-sempa", "chenrezig"),
            Catalogue.orderedIdsAfterAdding(existing, byId("refuge")),
        )
        assertEquals(
            listOf("short-refuge", "dorje-sempa", "mandala", "chenrezig"),
            Catalogue.orderedIdsAfterAdding(existing, byId("mandala")),
        )
        assertEquals(
            listOf("short-refuge", "dorje-sempa", "chenrezig", "amitabha"),
            Catalogue.orderedIdsAfterAdding(existing, byId("amitabha")),
        )
    }
}
