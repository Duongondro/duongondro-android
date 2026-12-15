package app.duongondro.core

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

/**
 * One logged session of one practice. Personal: inside the sealed blobs once
 * sync exists, never published. Carries no source (button, watch, custom).
 *
 * @property amount count added; 0 for a streak-only "done today".
 * @property startExact true when the user tapped Start, otherwise estimated.
 * @property chosenDay the user's choice in the after-midnight sheet; null means the start's own date.
 * @property correction a correction of the practice's count (design decision 34): [amount] is the
 *   change, possibly negative; it counts toward the total and rounds, never a day, malas or the streak.
 */
data class Session(
    val id: UUID = UUID.randomUUID(),
    val practiceId: String,
    val amount: Int,
    val startedAt: Instant,
    val startExact: Boolean,
    val zoneId: String,
    val chosenDay: LocalDate? = null,
    val loggedAt: Instant,
    val correction: Boolean = false,
) {
    val zone: ZoneId get() = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.of("UTC"))

    /** The day this session counts for: the local date it started on, unless the user chose. */
    val day: LocalDate get() = chosenDay ?: civilDate(startedAt, zone)

    val streakEvent: Streak.Event get() = Streak.Event.Session(startedAt, zone, chosenDay)
}

/**
 * Which day a session just logged counts for (design: Social › Which day a
 * session counts for, decision 18), and the after-midnight sheet that names it.
 *
 * - The night belongs to the day before: a session logged before 02:00 local
 *   time counts for the previous day, and the first one of the night opens the
 *   sheet with a one-tap switch to the logging day. Later sessions of the same
 *   night (logged since midnight, before 02:00) follow that answer without asking.
 * - The night outlasts 02:00 while the person keeps practising: a session logged
 *   after 02:00, less than 40 minutes after a session that counted for the day
 *   before its own logging day, counts for that same day, without a sheet; a gap
 *   of 40 minutes or more ends the night.
 * - Any other session counts for the local date of its (estimated) start.
 *
 * Nothing is backdated further than one day.
 */
data class AfterMidnight(val countedFor: LocalDate, val alternative: LocalDate, val startedAround: Instant) {
    /** The day a session counts for, and the sheet to show for it, if any. */
    data class Settled(val day: LocalDate, val sheet: AfterMidnight?)

    companion object {
        val CUTOFF: LocalTime = LocalTime.of(2, 0)
        val CHAIN: Duration = Duration.ofMinutes(40)

        /**
         * Settles the day of [session], just finalised, given the sessions logged
         * before it (any practice). Exactly timed sessions from early builds and
         * corrections keep their own day.
         */
        fun settle(session: Session, earlier: List<Session>): Settled {
            if (session.startExact || session.correction) return Settled(session.day, null)
            val zone = session.zone
            val logged = session.loggedAt.atZone(zone)
            val loggedDay = logged.toLocalDate()
            val before = earlier.filter { !it.correction && it.id != session.id && it.loggedAt.isBefore(session.loggedAt) }
            if (logged.toLocalTime().isBefore(CUTOFF)) {
                // The first session of the night asks; the rest follow its answer.
                val sameNight = before.filter {
                    val l = it.loggedAt.atZone(zone)
                    l.toLocalDate() == loggedDay && l.toLocalTime().isBefore(CUTOFF)
                }.maxByOrNull { it.loggedAt }
                if (sameNight != null && (sameNight.day == loggedDay || sameNight.day == loggedDay.minusDays(1))) {
                    return Settled(sameNight.day, null)
                }
                val day = loggedDay.minusDays(1)
                return Settled(day, AfterMidnight(day, loggedDay, session.startedAt))
            }
            val previous = before.maxByOrNull { it.loggedAt }
            if (previous != null && Duration.between(previous.loggedAt, session.loggedAt) < CHAIN) {
                val previousLogged = civilDate(previous.loggedAt, previous.zone)
                if (previous.day == previousLogged.minusDays(1) && previous.day == loggedDay.minusDays(1)) {
                    return Settled(previous.day, null)
                }
            }
            return Settled(civilDate(session.startedAt, zone), null)
        }
    }
}

/**
 * The undo window after +mala, +custom or "done today". The session is written
 * to the phone's database at once, marked pending, so every number includes it
 * and a crash cannot lose it; Undo deletes that row outright. A pending row is
 * never synced: it becomes final, and syncs, when the window closes.
 *
 * @property sessionId the pending row's id, kept when the window is extended.
 */
data class PendingLog(
    val practiceId: String,
    val amount: Int,
    val openedAt: Instant,
    val deadline: Instant,
    val sessionId: UUID = uuidV7(openedAt),
) {
    /** Another +mala on the same practice inside the window extends it. */
    fun add(more: Int, now: Instant): PendingLog = copy(amount = amount + more, deadline = now + WINDOW)

    fun isDue(now: Instant): Boolean = now >= deadline

    /** The session this window writes: its start is estimated from when the window opened. */
    fun session(zone: ZoneId, timedLengths: List<Duration>) = Session(
        id = sessionId, practiceId = practiceId, amount = amount,
        startedAt = SessionStart.estimate(openedAt, null, timedLengths),
        startExact = false, zoneId = zone.id, loggedAt = openedAt,
    )

    companion object {
        val WINDOW: Duration = Duration.ofSeconds(5)

        fun open(practiceId: String, amount: Int, now: Instant) = PendingLog(practiceId, amount, now, now + WINDOW)

        /**
         * Whether a pending row found on launch is final by now: its window has
         * passed, or it ends further ahead than a window can (the clock moved
         * back), so a row can never stay pending for good.
         */
        fun isOver(deadline: Instant, now: Instant): Boolean = now >= deadline || deadline > now + WINDOW
    }
}

/**
 * Estimated start of a session logged at the end: exact when the user tapped
 * Start, otherwise the logging time minus the typical session length.
 */
object SessionStart {
    val DEFAULT_LENGTH: Duration = Duration.ofHours(1)

    fun estimate(loggedAt: Instant, tappedStart: Instant?, timedLengths: List<Duration>): Instant =
        tappedStart ?: (loggedAt - (median(timedLengths) ?: DEFAULT_LENGTH))

    /** Lengths of the sessions the user timed with Start. */
    fun timedLengths(sessions: List<Session>): List<Duration> =
        sessions.filter { it.startExact && !it.correction }.map { Duration.between(it.startedAt, it.loggedAt) }.filter { !it.isNegative && !it.isZero }

    internal fun median(xs: List<Duration>): Duration? {
        if (xs.isEmpty()) return null
        val s = xs.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]).dividedBy(2)
    }
}

/** A practice the user tracks: a catalogue entry plus their own settings. */
data class TrackedPractice(
    val practice: Practice,
    private val wantsStreakOnly: Boolean = false,
    /** Count brought in from paper or a spreadsheet, across all rounds. */
    val openingCount: Int = 0,
    val archived: Boolean = false,
    val sortOrder: Int = 0,
) {
    val id: String get() = practice.id

    /** A "done today" check with no count (never for ngöndro). */
    val streakOnly: Boolean get() = practice.streakOnlyAllowed && wantsStreakOnly

    fun lifetime(sessions: List<Session>): Int = maxOf(0, unclampedLifetime(sessions))

    /** The total before clamping at zero: what a correction is measured against, so the total ends exactly where typed. */
    fun unclampedLifetime(sessions: List<Session>): Int =
        maxOf(0, openingCount) + sessions.filter { it.practiceId == id }.sumOf { it.amount }

    /** Round progress, or null for open-ended or streak-only practices. */
    fun rounds(sessions: List<Session>): RoundProgress? {
        val target = practice.target
        if (streakOnly || target == null || target <= 0) return null
        return RoundProgress.of(lifetime(sessions), target)
    }

    companion object {
        /**
         * The opening count for someone in `round` (1-based) with `inRound` done.
         * In round 1 the count may run past the target (a lifetime total typed in
         * one go); in a later round it stops short of the target.
         */
        fun openingCount(round: Int, inRound: Int, target: Int?): Int {
            if (target == null || target <= 0) return maxOf(0, inRound)
            val r = maxOf(1, round)
            val count = if (r > 1) minOf(maxOf(0, inRound), target - 1) else maxOf(0, inRound)
            return (r - 1) * target + count
        }
    }
}

/**
 * A private streak seed from onboarding: counts on the user's own Today, never
 * in public streaks or the leaderboard.
 */
data class StreakSeed(val practiceId: String, val days: Int, val longest: Int? = null, val lastDay: LocalDate, val zoneId: String) {
    val streakSeed: Streak.Seed get() = Streak.Seed(days, lastDay, runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.of("UTC")))
}

/** One practice's streak from its sessions and optional seed. */
fun Streak.of(practiceId: String, sessions: List<Session>, seed: StreakSeed?, now: Instant, zone: ZoneId): Streak.Result {
    val r = compute(
        events = sessions.filter { it.practiceId == practiceId && !it.correction }.map { it.streakEvent },
        seed = seed?.takeIf { it.practiceId == practiceId }?.streakSeed,
        now = now, nowZone = zone,
    )
    val longest = seed?.longest ?: return r
    return r.copy(longest = maxOf(r.longest, longest))
}

/**
 * The headline streak on Today: days with any practice. With several seeds,
 * the one that gives the longest current streak wins.
 */
fun Streak.headline(sessions: List<Session>, seeds: List<StreakSeed>, now: Instant, zone: ZoneId): Streak.Result {
    val events = sessions.filter { !it.correction }.map { it.streakEvent }
    return (listOf<Streak.Seed?>(null) + seeds.map { it.streakSeed })
        .map { compute(events, it, now, zone) }
        .maxWith(compareBy<Streak.Result> { it.current }.thenBy { it.longest })
}

/**
 * A version 7 UUID (RFC 9562): 48 bits of Unix milliseconds, then random bits.
 * Session ids are v7, as on iOS; the server accepts no other version.
 */
fun uuidV7(at: Instant, random: java.security.SecureRandom = SessionIds.random): UUID {
    val bytes = ByteArray(16).also(random::nextBytes)
    val ms = at.toEpochMilli()
    for (i in 0 until 6) bytes[i] = (ms ushr (40 - 8 * i)).toByte()
    bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x70).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
    val b = java.nio.ByteBuffer.wrap(bytes)
    return UUID(b.long, b.long)
}

val UUID.isV7: Boolean get() = version() == 7 && variant() == 2

internal object SessionIds {
    val random = java.security.SecureRandom()
}
