package app.duongondro.core.sync

import app.duongondro.core.StreakSeed
import app.duongondro.core.TrackedPractice
import app.duongondro.core.crypto.E2EE
import app.duongondro.core.crypto.bytes
import app.duongondro.core.crypto.uuidOf
import app.duongondro.core.parseCivilDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * A practice's own settings as the practice logs carry them (docs/crypto.md in
 * duongondro-api, Practice record): encrypted as a session is, one per practice,
 * under an id every phone of the account computes alike ([PracticeRecords.id]).
 * Properties are declared in key order, so the JSON is written with sorted keys,
 * as iOS writes it.
 */
@Serializable
data class PracticeRecord(
    val archived: Boolean = false,
    val kind: String = KIND,
    val malaSize: Int? = null,
    val openingCount: Int = 0,
    val order: Int = 0,
    val practice: String,
    val practiceName: String? = null,
    val seed: Seed? = null,
    /** When a person last changed a setting, Unix milliseconds; 0 for state from before practice records. */
    val settingsAt: Long = 0,
    val streakOnly: Boolean = false,
    val target: Int? = null,
    val updatedAt: Long = 0,
) {
    /** The streak brought in at onboarding. */
    @Serializable
    data class Seed(val days: Int, val lastDay: String, val longest: Int? = null, val tz: String) {
        fun streakSeed(practice: String): StreakSeed? =
            parseCivilDate(lastDay)?.let { StreakSeed(practice, days, longest, it, tz) }

        companion object {
            fun of(s: StreakSeed) = Seed(s.days, s.lastDay.toString(), s.longest, s.zoneId)
        }
    }

    fun encoded(): ByteArray = PracticeRecords.json.encodeToString(serializer(), this).toByteArray()

    /** Whether this side went through onboarding with counts: it wins ties between carried-over settings. */
    val onboarding: Boolean get() = openingCount > 0 || seed != null

    /** Everything but the time, for "did the merge change anything". */
    val content: PracticeRecord get() = copy(updatedAt = 0)

    /** The settings fields alone, as the canonical JSON the merge compares. */
    internal fun canonicalSettings(): ByteArray = PracticeRecords.json.encodeToString(
        Settings.serializer(), Settings(archived, malaSize, order, practiceName, streakOnly, target),
    ).toByteArray()

    @Serializable
    internal data class Settings(
        val archived: Boolean, val malaSize: Int? = null, val order: Int, val practiceName: String? = null,
        val streakOnly: Boolean, val target: Int? = null,
    )

    companion object {
        const val KIND = "practice"

        /** The record a phone's state makes, without its time. */
        fun of(p: TrackedPractice, seed: StreakSeed?, settingsAt: Long) = PracticeRecord(
            archived = p.archived,
            malaSize = p.practice.malaSize,
            openingCount = p.openingCount,
            order = p.sortOrder,
            practice = p.id,
            practiceName = if (p.practice.isCustom) p.practice.name else null,
            seed = seed?.takeIf { it.practiceId == p.id }?.let(Seed::of),
            settingsAt = settingsAt,
            streakOnly = p.streakOnly,
            target = p.practice.target,
        )
    }
}

object PracticeRecords {
    const val LABEL_RECORD = "duongondro/v1/practice-record"

    internal val json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    @Serializable
    private class Kind(val kind: String? = null)

    /** Whether opened json is a practice record rather than a session. */
    fun isRecord(json: ByteArray): Boolean =
        runCatching { this.json.decodeFromString(Kind.serializer(), json.decodeToString()).kind == PracticeRecord.KIND }.getOrDefault(false)

    fun decode(json: ByteArray): PracticeRecord = this.json.decodeFromString(PracticeRecord.serializer(), json.decodeToString())

    /** A practice record's log id: an HMAC of the practice id under a key from the identity seed, shaped as a UUIDv7. */
    fun id(identitySeed: ByteArray, user: UUID, practice: String): UUID {
        val h = E2EE.mac(E2EE.derive(identitySeed, user.bytes, LABEL_RECORD), practice.toByteArray())
        h[6] = (0x70 or (h[6].toInt() and 0x0f)).toByte()
        h[8] = (0x80 or (h[8].toInt() and 0x3f)).toByte()
        return uuidOf(h.copyOf(16))!!
    }

    /**
     * Merges two records of one practice, field by field (docs/crypto.md, Merging):
     * the settings from the side with the higher (settingsAt, onboarding,
     * canonical settings), the higher opening count, and the later seed. The
     * result does not depend on which side is which; its time is [local]'s.
     */
    fun merge(local: PracticeRecord, remote: PracticeRecord): PracticeRecord {
        val settings = if (settingsRank(remote) > settingsRank(local)) remote else local
        return settings.copy(
            openingCount = maxOf(local.openingCount, remote.openingCount),
            seed = laterSeed(local.seed, remote.seed),
            updatedAt = local.updatedAt,
        )
    }

    private fun settingsRank(r: PracticeRecord): Rank = Rank(r.settingsAt, if (r.onboarding) 1 else 0, r.canonicalSettings())

    private class Rank(val at: Long, val onboarding: Int, val canonical: ByteArray) : Comparable<Rank> {
        override fun compareTo(other: Rank): Int {
            at.compareTo(other.at).let { if (it != 0) return it }
            onboarding.compareTo(other.onboarding).let { if (it != 0) return it }
            return compareBytes(canonical, other.canonical)
        }
    }

    internal fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    /** The later `lastDay`, then more days, then the longer longest; any seed wins over none. */
    fun laterSeed(a: PracticeRecord.Seed?, b: PracticeRecord.Seed?): PracticeRecord.Seed? {
        if (a == null) return b
        if (b == null) return a
        val byDay = a.lastDay.compareTo(b.lastDay)
        if (byDay != 0) return if (byDay > 0) a else b
        if (a.days != b.days) return if (a.days > b.days) a else b
        if (a.longest != b.longest) return if ((a.longest ?: -1) > (b.longest ?: -1)) a else b
        return if (a.tz >= b.tz) a else b
    }
}
