package app.duongondro.data

import app.duongondro.core.Catalogue
import app.duongondro.core.Practice
import app.duongondro.core.PracticeGroup
import app.duongondro.core.Session
import app.duongondro.core.StreakSeed
import app.duongondro.core.TrackedPractice
import app.duongondro.core.parseCivilDate
import app.duongondro.model.BackupData
import app.duongondro.model.Preferences
import app.duongondro.model.Snapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Re-imports a Duongöndro backup exported as a JSON or CSV `.zip` archive (containing
 * `practice.json`), or a bare `practice.json` file (design#40). Works for both local-only
 * and synced accounts; merging is non-destructive and marks imported rows dirty for sync.
 */
object DataImport {
    const val SUPPORTED_FORMAT = "duongondro/practice-export/v1"

    class InvalidBackupException(message: String) : IllegalArgumentException(message)

    data class Preview(
        val data: BackupData,
        val newPractices: Int,
        val newSessions: Int,
    ) {
        val hasNewData: Boolean get() = newPractices > 0 || newSessions > 0
    }

    @Serializable
    private data class PracticeFileIn(
        val format: String = "",
        val preferences: PreferencesIn? = null,
        val practices: List<PracticeIn> = emptyList(),
        val sessions: List<SessionIn> = emptyList(),
        val streakSeeds: List<SeedIn> = emptyList(),
    )

    @Serializable
    private data class PreferencesIn(
        val malaSize: Int = 108,
        val finishedShortRefuge: Boolean = false,
        val finishedNgondro: Boolean = false,
        val reminderMinutesAfterMidnight: Int? = null,
        val discreetNotifications: Boolean = false,
        val usualTimeNudge: Boolean = false,
    )

    @Serializable
    private data class PracticeIn(
        val id: String,
        val name: String,
        val secondName: String? = null,
        val group: String = "anyTime",
        val custom: Boolean = false,
        val target: Int? = null,
        val streakOnly: Boolean = false,
        val malaSize: Int? = null,
        val archived: Boolean = false,
        val openingCount: Int = 0,
        val sortOrder: Int? = null,
    )

    @Serializable
    private data class SessionIn(
        val id: String,
        val practiceId: String,
        val amount: Int,
        val startedAt: String,
        val startExact: Boolean = false,
        val timeZone: String = "UTC",
        val day: String? = null,
        val dayChosenByUser: Boolean = false,
        val loggedAt: String,
        val correction: Boolean = false,
    )

    @Serializable
    private data class SeedIn(
        val practiceId: String,
        val days: Int,
        val longest: Int? = null,
        val lastDay: String,
        val timeZone: String = "UTC",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Extracts and parses `practice.json` from a `.zip` archive or bare JSON bytes.
     * Throws [InvalidBackupException] when the file is not a recognised Duongöndro backup.
     */
    fun parse(bytes: ByteArray): BackupData {
        val rawJson = extractPracticeJson(bytes)
        val parsed = try {
            json.decodeFromString(PracticeFileIn.serializer(), rawJson)
        } catch (e: Exception) {
            throw InvalidBackupException("Could not read practice.json: ${e.message ?: "invalid JSON"}")
        }
        if (parsed.format != SUPPORTED_FORMAT) {
            throw InvalidBackupException("Unsupported backup format: ${parsed.format.ifBlank { "missing format" }}")
        }

        val practices = parsed.practices.mapIndexed { idx, p ->
            val builtIn = Catalogue.builtIn.firstOrNull { it.id == p.id }
            val practice = if (builtIn != null && !p.custom) {
                builtIn.copy(target = p.target, malaSize = p.malaSize)
            } else {
                Practice(
                    id = p.id,
                    name = p.name.ifBlank { p.id },
                    secondName = p.secondName,
                    group = parseGroup(p.group),
                    target = p.target,
                    allowStreakOnly = true,
                    malaSize = p.malaSize,
                    isCustom = p.custom || builtIn == null,
                )
            }
            TrackedPractice(
                practice = practice,
                wantsStreakOnly = p.streakOnly,
                openingCount = maxOf(0, p.openingCount),
                archived = p.archived,
                sortOrder = p.sortOrder ?: idx,
            )
        }

        val sessions = parsed.sessions.mapNotNull { s ->
            val id = runCatching { UUID.fromString(s.id) }.getOrNull() ?: return@mapNotNull null
            val startedAt = runCatching { Instant.parse(s.startedAt) }.getOrNull() ?: return@mapNotNull null
            val loggedAt = runCatching { Instant.parse(s.loggedAt) }.getOrNull() ?: startedAt
            val chosenDay = if (s.dayChosenByUser && !s.day.isNullOrBlank()) {
                runCatching { parseCivilDate(s.day) }.getOrNull()
            } else null
            Session(
                id = id,
                practiceId = s.practiceId,
                amount = s.amount,
                startedAt = startedAt,
                startExact = s.startExact,
                zoneId = s.timeZone.ifBlank { "UTC" },
                chosenDay = chosenDay,
                loggedAt = loggedAt,
                correction = s.correction,
            )
        }

        val seeds = parsed.streakSeeds.mapNotNull { s ->
            val lastDay = runCatching { parseCivilDate(s.lastDay) }.getOrNull() ?: return@mapNotNull null
            if (s.days <= 0) return@mapNotNull null
            StreakSeed(
                practiceId = s.practiceId,
                days = s.days,
                longest = s.longest,
                lastDay = lastDay,
                zoneId = s.timeZone.ifBlank { "UTC" },
            )
        }

        val prefs = parsed.preferences?.let { pr ->
            Preferences(
                onboarded = true,
                finishedShortRefuge = pr.finishedShortRefuge,
                finishedNgondro = pr.finishedNgondro,
                malaSize = pr.malaSize.coerceIn(1, 10_000),
                reminderMinutes = pr.reminderMinutesAfterMidnight,
                discreetNotifications = pr.discreetNotifications,
                usualTimeNudge = pr.usualTimeNudge,
            )
        }

        return BackupData(practices = practices, sessions = sessions, seeds = seeds, preferences = prefs)
    }

    /** Computes how many new practices and sessions would be added to [snapshot]. */
    fun preview(bundle: BackupData, snapshot: Snapshot, knownSessionIds: Set<UUID> = emptySet()): Preview {
        val existingPractices = snapshot.practices.mapTo(HashSet()) { it.id }
        val existingSessions = HashSet<UUID>(knownSessionIds).apply { snapshot.sessions.forEach { add(it.id) } }
        val allPracticeIds = HashSet(existingPractices).apply { bundle.practices.forEach { add(it.id) } }
        val newPractices = bundle.practices.count { it.id !in existingPractices }
        val newSessions = bundle.sessions.count { it.id !in existingSessions && it.practiceId in allPracticeIds }
        return Preview(bundle, newPractices, newSessions)
    }

    private fun extractPracticeJson(bytes: ByteArray): String {
        if (bytes.isEmpty()) throw InvalidBackupException("The selected file is empty.")
        // ZIP local file header starts with PK\x03\x04
        val isZip = bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        if (!isZip) {
            val text = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (text.startsWith("{")) return text
            throw InvalidBackupException("Not a Duongöndro backup (.zip or practice.json).")
        }
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val baseName = entry.name.substringAfterLast('/')
                if (!entry.isDirectory && baseName == "practice.json") {
                    return zis.readBytes().toString(Charsets.UTF_8)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        throw InvalidBackupException("No practice.json found inside this ZIP archive.")
    }

    private fun parseGroup(raw: String): PracticeGroup = when (raw.lowercase()) {
        "beforengondro" -> PracticeGroup.BeforeNgondro
        "ngondro" -> PracticeGroup.Ngondro
        "afterngondro" -> PracticeGroup.AfterNgondro
        else -> PracticeGroup.AnyTime
    }
}
