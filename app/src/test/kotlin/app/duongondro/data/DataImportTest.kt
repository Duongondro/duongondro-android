package app.duongondro.data

import app.duongondro.core.Catalogue
import app.duongondro.core.Practice
import app.duongondro.core.PracticeGroup
import app.duongondro.core.Session
import app.duongondro.core.StreakSeed
import app.duongondro.core.TrackedPractice
import app.duongondro.core.export.CsvExport
import app.duongondro.core.export.ExportContent
import app.duongondro.model.InMemoryStore
import app.duongondro.model.Preferences
import app.duongondro.model.Snapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DataImportTest {
    private val now = Instant.parse("2026-12-15T10:00:00Z")
    private val zone = ZoneId.of("Europe/Warsaw")

    private fun sampleSnapshot(): Snapshot {
        val dorje = TrackedPractice(Catalogue.builtIn.first { it.id == "dorje-sempa" }, openingCount = 10_000, sortOrder = 0)
        val custom = TrackedPractice(
            Practice("custom-1", "Evening Sitting", null, PracticeGroup.AnyTime, null, allowStreakOnly = true, isCustom = true),
            wantsStreakOnly = true,
            sortOrder = 1,
        )
        val s1 = Session(
            id = UUID.fromString("0193a1b2-c3d4-7000-8000-000000000001"),
            practiceId = "dorje-sempa",
            amount = 108,
            startedAt = Instant.parse("2026-12-14T23:30:00Z"),
            startExact = false,
            zoneId = "Europe/Warsaw",
            chosenDay = LocalDate.of(2026, 12, 14),
            loggedAt = Instant.parse("2026-12-15T00:30:00Z"),
            correction = false,
        )
        val s2 = Session(
            id = UUID.fromString("0193a1b2-c3d4-7000-8000-000000000002"),
            practiceId = "dorje-sempa",
            amount = -50,
            startedAt = Instant.parse("2026-12-15T08:00:00Z"),
            startExact = true,
            zoneId = "Europe/Warsaw",
            chosenDay = null,
            loggedAt = Instant.parse("2026-12-15T08:00:00Z"),
            correction = true,
        )
        val seed = StreakSeed("dorje-sempa", days = 27, longest = 54, lastDay = LocalDate.of(2026, 12, 13), zoneId = "Europe/Warsaw")
        return Snapshot(
            practices = listOf(dorje, custom),
            sessions = listOf(s1, s2),
            seeds = listOf(seed),
            preferences = Preferences(onboarded = true, finishedShortRefuge = true, finishedNgondro = true, malaSize = 108),
        )
    }

    @Test fun roundTripsJsonZipIntoEmptyStore() = runBlocking {
        val original = sampleSnapshot()
        val zip = DataExport.zip(original, server = null, appVersion = "0.7 (9)", now = now)
        val parsed = DataImport.parse(zip)

        val target = InMemoryStore()
        val preview = DataImport.preview(parsed, target.snapshot.value)
        assertEquals(2, preview.newPractices)
        assertEquals(2, preview.newSessions)
        assertTrue(preview.hasNewData)

        val result = target.importBackup(parsed)
        assertEquals(2, result.practicesAdded)
        assertEquals(2, result.sessionsAdded)

        val restored = target.snapshot.value
        assertEquals(2, restored.practices.size)
        assertEquals(10_000, restored.practices.first { it.id == "dorje-sempa" }.openingCount)
        assertTrue(restored.practices.first { it.id == "custom-1" }.practice.isCustom)
        assertEquals(2, restored.sessions.size)
        assertEquals(LocalDate.of(2026, 12, 14), restored.sessions[0].chosenDay)
        assertTrue(restored.sessions[1].correction)
        assertEquals(-50, restored.sessions[1].amount)
        assertEquals(1, restored.seeds.size)
        assertEquals(27, restored.seeds[0].days)
        assertTrue(restored.preferences.finishedNgondro)
    }

    @Test fun csvZipWithEmbeddedManifestIsReimportable() {
        val original = sampleSnapshot()
        val content = ExportContent.build(
            practices = original.practices,
            sessions = original.sessions,
            seeds = original.seeds,
            publicPractices = emptySet(),
            account = null,
            server = null,
            now = now,
            zone = zone,
        )
        val manifest = DataExport.practiceJson(original, "0.7 (9)", now).toByteArray(Charsets.UTF_8)
        val csvZip = CsvExport.zip(content, { it.english }, now, practiceJson = manifest)

        val parsed = DataImport.parse(csvZip)
        assertEquals(2, parsed.practices.size)
        assertEquals(2, parsed.sessions.size)
    }

    @Test fun barePracticeJsonIsReimportable() {
        val original = sampleSnapshot()
        val raw = DataExport.practiceJson(original, "0.7 (9)", now).toByteArray(Charsets.UTF_8)
        val parsed = DataImport.parse(raw)
        assertEquals(2, parsed.practices.size)
        assertEquals(2, parsed.sessions.size)
    }

    @Test fun mergeDeduplicatesExistingSessionsAndKeepsHigherOpeningCount() = runBlocking {
        val original = sampleSnapshot()
        val zip = DataExport.zip(original, server = null, appVersion = "0.7 (9)", now = now)
        val parsed = DataImport.parse(zip)

        val existingDorje = TrackedPractice(Catalogue.builtIn.first { it.id == "dorje-sempa" }, openingCount = 2_000, sortOrder = 0)
        val existingSession = original.sessions[0]
        val target = InMemoryStore(Snapshot(practices = listOf(existingDorje), sessions = listOf(existingSession)))

        val preview = DataImport.preview(parsed, target.snapshot.value)
        assertEquals(1, preview.newPractices)
        assertEquals(1, preview.newSessions)

        val result = target.importBackup(parsed)
        assertEquals(1, result.practicesAdded)
        assertEquals(1, result.sessionsAdded)
        assertEquals(10_000, target.snapshot.value.practices.first { it.id == "dorje-sempa" }.openingCount)
        assertEquals(2, target.snapshot.value.sessions.size)

        val secondPreview = DataImport.preview(parsed, target.snapshot.value)
        assertFalse(secondPreview.hasNewData)
    }

    @Test fun rejectsZipWithoutPracticeJson() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("README.txt"))
            z.write("hello".toByteArray())
            z.closeEntry()
        }
        try {
            DataImport.parse(out.toByteArray())
            fail("Expected InvalidBackupException")
        } catch (_: DataImport.InvalidBackupException) {
            // expected
        }
    }
}
