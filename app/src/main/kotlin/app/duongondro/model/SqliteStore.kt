package app.duongondro.model

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.duongondro.core.Catalogue
import app.duongondro.core.PendingLog
import app.duongondro.core.Practice
import app.duongondro.core.PracticeGroup
import app.duongondro.core.Session
import app.duongondro.core.StreakSeed
import app.duongondro.core.TrackedPractice
import app.duongondro.core.parseCivilDate
import app.duongondro.core.isV7
import app.duongondro.core.sync.DirtyRecord
import app.duongondro.core.sync.Erased
import app.duongondro.core.sync.PinnedFriend
import app.duongondro.core.sync.PracticeRecord
import app.duongondro.core.sync.PracticeRecords
import app.duongondro.core.sync.SocialDatabase
import app.duongondro.core.sync.SyncDatabase
import app.duongondro.core.sync.SyncRecord
import app.duongondro.core.sync.SyncState
import app.duongondro.core.sync.syncMillis
import app.duongondro.core.sync.toSyncTime
import app.duongondro.core.uuidV7
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The local SQLite database: the iOS app's tables and columns, in plain SQL.
 * Two storage details differ and need aligning before sync: times are Unix
 * milliseconds here (DATETIME text on iOS), and preferences are columns here
 * (one JSON row on iOS).
 * Every write goes through here and re-reads the snapshot, so the UI never
 * shows a state the database does not hold. Excluded from cloud backups and
 * device transfer (data_extraction_rules.xml): it holds plaintext counts.
 *
 * Sync (as iOS's AppDatabase): a session's `updated_at` orders writes under
 * last-write-wins, compared to the millisecond; a deletion is a mark
 * (`deleted_at`) so it syncs; `dirty` rows go up on the next push. [generation]
 * is bumped by [eraseAll], and a sync write naming an older one is refused.
 */
class SqliteStore(
    context: Context,
    name: String? = "duongondro.db",
    private val clock: () -> Instant = Instant::now,
) : Store, SyncDatabase, SocialDatabase {
    private val helper = Helper(context.applicationContext, name)
    private val lock = Mutex()
    private val state = MutableStateFlow(Snapshot())
    override val snapshot: StateFlow<Snapshot> = state.asStateFlow()

    /** Reads the database once; call before showing anything. */
    suspend fun load() = write { }

    /** A change by hand: its settings time is stamped when a setting differs from what is stored. */
    override suspend fun save(practice: TrackedPractice) = write { upsert(it, practice, edited = true) }

    /** Reorders practices by ID; only practices whose sort_order changed are marked dirty for sync. */
    override suspend fun reorder(ids: List<String>) = write { db ->
        val now = clock().syncMillis()
        ids.forEachIndexed { i, id ->
            db.execSQL(
                "UPDATE practices SET sort_order = ?, dirty = 1, settings_at = ?, changed_at = ? WHERE id = ? AND sort_order != ?",
                arrayOf<Any>(i, now, nextPracticeStamp(db, id), id, i),
            )
        }
    }

    override suspend fun insert(session: Session) = write { db ->
        db.insertOrThrow("sessions", null, ContentValues().apply {
            put("updated_at", clock().toSyncTime().toEpochMilli())
            put("id", session.id.toString())
            put("practice_id", session.practiceId)
            put("amount", session.amount)
            put("started_at", session.startedAt.toEpochMilli())
            put("start_exact", session.startExact)
            put("time_zone", session.zoneId)
            put("chosen_day", session.chosenDay?.toString())
            put("logged_at", session.loggedAt.toEpochMilli())
            put("correction", session.correction.bit)
        })
    }

    /**
     * A session in its undo window: written at once with `pending_until`, so the
     * screen counts it and a crash keeps it; [dirtySessions] skips it until
     * [finalise]. Extending the window updates the same row.
     */
    override suspend fun savePending(session: Session, until: Instant) = write { db ->
        val values = ContentValues().apply {
            put("practice_id", session.practiceId)
            put("amount", session.amount)
            put("started_at", session.startedAt.toEpochMilli())
            put("start_exact", session.startExact)
            put("time_zone", session.zoneId)
            put("chosen_day", session.chosenDay?.toString())
            put("logged_at", session.loggedAt.toEpochMilli())
            put("updated_at", clock().syncMillis())
            put("pending_until", until.toEpochMilli())
        }
        val id = session.id.toString()
        val exists = db.rawQuery("SELECT 1 FROM sessions WHERE id = ?", arrayOf(id)).use { it.moveToFirst() }
        if (!exists) {
            values.put("id", id)
            db.insertOrThrow("sessions", null, values)
        } else {
            // Only a row still pending: a final one is the server's business now.
            db.update("sessions", values, "id = ? AND pending_until IS NOT NULL", arrayOf(id))
        }
    }

    /** Undo: the pending row goes outright. It was never synced, so no tombstone is needed. */
    override suspend fun discardPending(id: UUID) = write { db ->
        db.execSQL("DELETE FROM sessions WHERE id = ? AND pending_until IS NOT NULL", arrayOf(id.toString()))
    }

    override suspend fun finalise(id: UUID): Session? = writeFor(null) { db -> finaliseRow(db, id.toString()) }

    override suspend fun finaliseDue(now: Instant): List<Session> = writeFor(null) { db ->
        db.rawQuery("SELECT id, pending_until FROM sessions WHERE pending_until IS NOT NULL", null)
            .all { c -> c.str("id")!! to Instant.ofEpochMilli(c.long("pending_until")) }
            .filter { (_, until) -> PendingLog.isOver(until, now) }
            .mapNotNull { (id, _) -> finaliseRow(db, id) }
    }

    /** Pending becomes final and dirty, stamped now, so the next push sends it. */
    private fun finaliseRow(db: SQLiteDatabase, id: String): Session? {
        val values = ContentValues().apply {
            putNull("pending_until")
            put("dirty", 1)
            put("updated_at", nextStamp(db, UUID.fromString(id)))
        }
        if (db.update("sessions", values, "id = ? AND pending_until IS NOT NULL", arrayOf(id)) == 0) return null
        return db.rawQuery("SELECT * FROM sessions WHERE id = ?", arrayOf(id)).all(::sessionOf).firstOrNull()
    }

    override suspend fun choose(day: LocalDate?, forSession: UUID) = write { db ->
        db.execSQL("UPDATE sessions SET chosen_day = ?, updated_at = ?, dirty = 1 WHERE id = ?",
            arrayOf<Any?>(day?.toString(), nextStamp(db, forSession), forSession.toString()))
    }

    /**
     * A change's time: now, but always after the row's last change, so a local
     * edit made after pulling a newer remote one (or after the clock moved back)
     * still wins under last-write-wins.
     */
    private fun nextStamp(db: SQLiteDatabase, id: UUID): Long {
        val now = clock().syncMillis()
        val last = db.rawQuery("SELECT updated_at FROM sessions WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
        return if (last != null && last >= now) last + 1 else now
    }

    override suspend fun save(preferences: Preferences) = write { savePreferences(it, preferences) }

    override suspend fun completeOnboarding(practices: List<TrackedPractice>, seeds: List<StreakSeed>, preferences: Preferences) =
        write { db ->
            practices.forEach { upsert(db, it, edited = true) }
            seeds.forEach { s ->
                db.insertWithOnConflict("streak_seeds", null, ContentValues().apply {
                    put("practice_id", s.practiceId)
                    put("days", s.days)
                    put("longest", s.longest)
                    put("last_day", s.lastDay.toString())
                    put("time_zone", s.zoneId)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            savePreferences(db, preferences)
        }

    /**
     * Merges a parsed backup into the local database in one transaction. Existing
     * sessions (including deleted tombstones) are never overwritten or duplicated;
     * new practices, sessions and improved seeds/opening counts are marked dirty so
     * an online account syncs them cleanly.
     */
    override suspend fun importBackup(backup: BackupData): ImportResult = writeFor(null) { db ->
        val current = read(db)
        val hadNoPractices = current.practices.isEmpty()
        val existingPractices = current.practices.associateBy { it.id }
        val knownPractices = existingPractices.keys.toMutableSet()
        var practicesAdded = 0
        var sessionsAdded = 0
        val nowMs = clock().syncMillis()

        for (p in backup.practices) {
            val existing = existingPractices[p.id]
            if (existing == null) {
                upsert(db, p, edited = true)
                knownPractices.add(p.id)
                practicesAdded++
            } else if (p.openingCount > existing.openingCount) {
                upsert(db, existing.copy(openingCount = p.openingCount), edited = false)
            }
        }

        val knownSessions = db.rawQuery("SELECT id FROM sessions", null).all { it.getString(0) }
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.toMutableSet()
        for (s in backup.sessions) {
            if (s.practiceId !in knownPractices || !knownSessions.add(s.id)) continue
            db.insertOrThrow("sessions", null, ContentValues().apply {
                put("id", s.id.toString())
                put("practice_id", s.practiceId)
                put("amount", s.amount)
                put("started_at", s.startedAt.toEpochMilli())
                put("start_exact", s.startExact)
                put("time_zone", s.zoneId)
                put("chosen_day", s.chosenDay?.toString())
                put("logged_at", s.loggedAt.toEpochMilli())
                put("correction", s.correction.bit)
                put("dirty", 1)
                put("updated_at", nowMs)
            })
            sessionsAdded++
        }

        val existingSeeds = current.seeds.associateBy { it.practiceId }
        for (s in backup.seeds) {
            if (s.practiceId !in knownPractices) continue
            val prev = existingSeeds[s.practiceId]
            val beats = prev == null ||
                s.lastDay > prev.lastDay ||
                (s.lastDay == prev.lastDay && s.days > prev.days) ||
                (s.lastDay == prev.lastDay && s.days == prev.days && (s.longest ?: 0) > (prev.longest ?: 0))
            if (beats) {
                db.insertWithOnConflict("streak_seeds", null, ContentValues().apply {
                    put("practice_id", s.practiceId)
                    put("days", s.days)
                    put("longest", s.longest)
                    put("last_day", s.lastDay.toString())
                    put("time_zone", s.zoneId)
                    put("dirty", 1)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                db.execSQL("UPDATE practices SET dirty = 1, changed_at = ? WHERE id = ?",
                    arrayOf<Any>(nextPracticeStamp(db, s.practiceId), s.practiceId))
            }
        }

        val importedPrefs = backup.preferences
        if (hadNoPractices && importedPrefs != null) {
            savePreferences(db, importedPrefs.copy(onboarded = true))
        } else if (importedPrefs?.finishedNgondro == true && !current.preferences.finishedNgondro) {
            savePreferences(db, current.preferences.copy(finishedNgondro = true))
        }

        ImportResult(practicesAdded, sessionsAdded)
    }

    /** Deletes every row, then VACUUM rewrites the file so deleted rows do not linger in free pages. */
    override suspend fun eraseAll() {
        write { db ->
            generationCounter.incrementAndGet()
            db.execSQL("DELETE FROM sync_state")
            db.execSQL("DELETE FROM friend_pins")
            db.execSQL("DELETE FROM friend_seqs")
            db.execSQL("DELETE FROM public_streaks")
            db.execSQL("DELETE FROM sessions")
            db.execSQL("DELETE FROM streak_seeds")
            db.execSQL("DELETE FROM practices")
            db.execSQL("DELETE FROM preferences")
        }
        withContext(Dispatchers.IO) {
            lock.withLock {
                val db = helper.writableDatabase
                db.execSQL("VACUUM")
                // VACUUM in WAL mode writes into the WAL; fold it into the file and
                // truncate it, so no old page survives in either.
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
        }
    }

    /** One transaction, then a fresh snapshot; refused with [Erased] when [generation] names one an erase has ended. */
    private suspend fun write(generation: Int? = null, block: (SQLiteDatabase) -> Unit): Unit = writeFor(generation, block)

    private suspend fun <T> writeFor(generation: Int?, block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            if (generation != null && generation != generationCounter.get()) throw Erased()
            val db = helper.writableDatabase
            db.beginTransaction()
            val result = try {
                block(db).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
            state.value = read(db)
            result
        }
    }

    private suspend fun <T> query(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block(helper.readableDatabase) }
    }

    // Sync

    private val generationCounter = AtomicInteger(0)
    override val generation: Int get() = generationCounter.get()

    override suspend fun syncState(): SyncState? = query { db ->
        db.rawQuery("SELECT * FROM sync_state WHERE id = 1", null).all { c ->
            SyncState(UUID.fromString(c.str("user_id")), c.long("key_version"), c.str("cursor"))
        }.firstOrNull()
    }

    override suspend fun saveSyncState(state: SyncState, generation: Int?) = write(generation) { db ->
        db.insertWithOnConflict("sync_state", null, ContentValues().apply {
            put("id", 1)
            put("user_id", state.user.toString().lowercase())
            put("key_version", state.keyVersion)
            put("cursor", state.cursor)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // Friends and public streaks (iOS's AppDatabase, phase 4)

    override suspend fun pinnedFriends(): List<PinnedFriend> = query { db ->
        db.rawQuery("SELECT * FROM friend_pins ORDER BY display_name, user_id", null).all(::pinnedFriend)
    }

    private fun pinnedFriend(c: Cursor) = PinnedFriend(
        UUID.fromString(c.str("user_id")), c.getBlob(c.getColumnIndexOrThrow("identity_pk")), c.str("display_name").orEmpty(),
        Instant.ofEpochMilli(c.long("pinned_at")), c.int("listed") == 1,
    )

    /** The first key seen is the one kept; the name follows the server, and the friend is listed again. */
    override suspend fun pin(user: UUID, identityPk: ByteArray, displayName: String, at: Instant, generation: Int?): PinnedFriend =
        writeFor(generation) { db ->
            val id = user.toString().lowercase()
            val updated = db.update("friend_pins", ContentValues().apply {
                put("display_name", displayName)
                put("listed", 1)
            }, "user_id = ?", arrayOf(id))
            if (updated == 0) db.insertOrThrow("friend_pins", null, ContentValues().apply {
                put("user_id", id)
                put("identity_pk", identityPk)
                put("display_name", displayName)
                put("pinned_at", at.toEpochMilli())
                put("listed", 1)
            })
            db.rawQuery("SELECT * FROM friend_pins WHERE user_id = ?", arrayOf(id)).all(::pinnedFriend).single()
        }

    /**
     * Pins a friend's identity key as an invitation proved it (its MAC under the
     * link's pin). The key the invite proved wins over anything pinned before,
     * so a re-invite is how a changed key gets sorted out; an empty name keeps
     * the one known.
     */
    override suspend fun repin(user: UUID, identityPk: ByteArray, displayName: String, at: Instant, generation: Int?) = write(generation) { db ->
        val id = user.toString().lowercase()
        val values = ContentValues().apply {
            put("identity_pk", identityPk)
            if (displayName.isNotEmpty()) put("display_name", displayName)
            put("pinned_at", at.toEpochMilli())
            put("listed", 1)
        }
        if (db.update("friend_pins", values, "user_id = ?", arrayOf(id)) == 0) {
            values.put("user_id", id)
            values.put("display_name", displayName)
            db.insertOrThrow("friend_pins", null, values)
        }
    }

    /** The pinned identity key of a friend, or null. */
    suspend fun pinnedKey(user: UUID): ByteArray? = query { db ->
        db.rawQuery("SELECT identity_pk FROM friend_pins WHERE user_id = ?", arrayOf(user.toString().lowercase())).use { c ->
            if (c.moveToFirst()) c.getBlob(0) else null
        }
    }

    override suspend fun keepFriends(listed: Set<UUID>, generation: Int?) = write(generation) { db ->
        db.rawQuery("SELECT user_id FROM friend_pins", null).all { it.getString(0) }.forEach { id ->
            val on = runCatching { UUID.fromString(id) in listed }.getOrDefault(false)
            db.execSQL("UPDATE friend_pins SET listed = ? WHERE user_id = ?", arrayOf<Any>(on.bit, id))
        }
    }

    override suspend fun forgetFriend(user: UUID) = write { db ->
        val id = user.toString().lowercase()
        db.execSQL("DELETE FROM friend_pins WHERE user_id = ?", arrayOf(id))
        db.execSQL("DELETE FROM friend_seqs WHERE user_id = ?", arrayOf(id))
    }

    override suspend fun seenSeq(user: UUID, practice: String): Long = query { db ->
        db.rawQuery("SELECT seq FROM friend_seqs WHERE user_id = ? AND practice = ?", arrayOf(user.toString().lowercase(), practice)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    override suspend fun noteSeq(user: UUID, practice: String, seq: Long, generation: Int?) = write(generation) { db ->
        val id = user.toString().lowercase()
        db.execSQL("UPDATE friend_seqs SET seq = MAX(seq, ?) WHERE user_id = ? AND practice = ?", arrayOf<Any>(seq, id, practice))
        db.execSQL("INSERT OR IGNORE INTO friend_seqs (user_id, practice, seq) VALUES (?, ?, ?)", arrayOf<Any>(id, practice, seq))
    }

    override suspend fun publicStreakSeqs(): Map<String, Long> = query { db ->
        db.rawQuery("SELECT practice_id, seq FROM public_streaks", null).all { it.getString(0) to it.getLong(1) }.toMap()
    }

    /** Makes a practice's streak public or private here; publishing is Social's. */
    override suspend fun setPublic(practice: String, isPublic: Boolean) = write { db ->
        if (isPublic) db.execSQL("INSERT OR IGNORE INTO public_streaks (practice_id) VALUES (?)", arrayOf(practice))
        else db.execSQL("DELETE FROM public_streaks WHERE practice_id = ?", arrayOf(practice))
    }

    override suspend fun isPublic(practice: String): Boolean = query { db ->
        db.rawQuery("SELECT 1 FROM public_streaks WHERE practice_id = ?", arrayOf(practice)).use { it.moveToFirst() }
    }

    override suspend fun savePublishedSeq(practice: String, seq: Long, generation: Int?) = write(generation) { db ->
        db.execSQL("UPDATE public_streaks SET seq = MAX(seq, ?) WHERE practice_id = ?", arrayOf<Any>(seq, practice))
    }

    /**
     * Practices this phone tracks that the server publishes for this account
     * become public here too; published ones it no longer lists (made private on
     * another phone) become private. Seq 0, never published yet, stays.
     */
    override suspend fun mergePublished(seqs: Map<String, Long>, generation: Int?) = write(generation) { db ->
        db.rawQuery("SELECT practice_id FROM public_streaks WHERE seq > 0", null).all { it.getString(0) }
            .filter { it !in seqs }
            .forEach { db.execSQL("DELETE FROM public_streaks WHERE practice_id = ?", arrayOf(it)) }
        for ((practice, seq) in seqs) {
            val known = db.rawQuery("SELECT 1 FROM practices WHERE id = ?", arrayOf(practice)).use { it.moveToFirst() }
            if (!known) continue
            db.execSQL("UPDATE public_streaks SET seq = MAX(seq, ?) WHERE practice_id = ?", arrayOf<Any>(seq, practice))
            db.execSQL("INSERT OR IGNORE INTO public_streaks (practice_id, seq) VALUES (?, ?)", arrayOf<Any>(practice, seq))
        }
    }

    /** For public streaks: final sessions only, so a tap still in its undo window is never published. */
    override suspend fun sessionsOf(practice: String) = snapshot.value.withoutPending().sessionsOf(practice)

    /** Deletes the practice (sessions, seeds, practices) and the sync state, keeping the preferences: another account's data leaving. */
    suspend fun erasePractice() = write { db ->
        generationCounter.incrementAndGet()
        db.execSQL("DELETE FROM sync_state")
        db.execSQL("DELETE FROM friend_pins")
        db.execSQL("DELETE FROM friend_seqs")
        db.execSQL("DELETE FROM public_streaks")
        db.execSQL("DELETE FROM sessions")
        db.execSQL("DELETE FROM streak_seeds")
        db.execSQL("DELETE FROM practices")
    }

    /**
     * Forgets the account this phone synced with (signing out); the sessions stay,
     * dirty, as in local mode. Its friends and public practices go with it: the
     * next account starts with none.
     */
    suspend fun clearSyncState() = write { db ->
        generationCounter.incrementAndGet()
        db.execSQL("DELETE FROM sync_state")
        db.execSQL("DELETE FROM friend_pins")
        db.execSQL("DELETE FROM friend_seqs")
        db.execSQL("DELETE FROM public_streaks")
        db.execSQL("UPDATE sessions SET dirty = 1")
        db.execSQL("UPDATE practices SET dirty = 1, record_at = NULL")
    }

    /** Changed since the server last acknowledged them; a session in its undo window never goes up. */
    override suspend fun dirtySessions(): List<SyncRecord> = query { db ->
        db.rawQuery("SELECT * FROM sessions WHERE dirty = 1 AND pending_until IS NULL ORDER BY updated_at, id", null).all(::syncRecord)
    }

    override suspend fun markSynced(id: UUID, updatedAt: Instant, generation: Int) = write(generation) { db ->
        db.execSQL("UPDATE sessions SET dirty = 0 WHERE id = ? AND updated_at = ?", arrayOf<Any>(id.toString(), updatedAt.syncMillis()))
    }

    /** Every session id, deleted rows included: a deletion not yet pushed must not come back from the server's copy. */
    suspend fun allSessionIds(): Set<UUID> = query { db ->
        db.rawQuery("SELECT id FROM sessions", null).all { UUID.fromString(it.getString(0)) }.toSet()
    }

    override suspend fun markAllDirty() = write { db ->
        db.execSQL("UPDATE sessions SET dirty = 1")
        db.execSQL("UPDATE practices SET dirty = 1")
    }

    /**
     * Gives every session whose id is not a UUIDv7 (logged before sync, with
     * version 4) a new v7 id from its logging time. Safe because such a session
     * never reached the server, which accepts only v7.
     */
    override suspend fun rekeyLegacySessionIds() = write { db ->
        db.rawQuery("SELECT id, logged_at FROM sessions", null).all { c -> c.str("id")!! to c.long("logged_at") }
            .filter { (id, _) -> !UUID.fromString(id).isV7 }
            .forEach { (id, loggedAt) ->
                db.execSQL("UPDATE sessions SET id = ?, dirty = 1 WHERE id = ?",
                    arrayOf(uuidV7(Instant.ofEpochMilli(loggedAt)).toString(), id))
            }
    }

    override suspend fun applyRemote(record: SyncRecord, practiceName: String?, generation: Int): Boolean = writeFor(generation) { db ->
        val s = record.session
        val id = s.id.toString()
        var pending = false
        val local = db.rawQuery("SELECT updated_at, pending_until FROM sessions WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) { pending = !c.isNull(1); if (c.isNull(0)) 0L else c.getLong(0) } else null
        }
        // A session in its undo window is this phone's alone: nothing from the server touches it.
        if (pending) return@writeFor false
        if (local != null && local >= record.updatedAt.syncMillis()) return@writeFor false
        // A deletion of a session this phone never had changes nothing here.
        if (local == null && record.deletedAt != null) return@writeFor false
        val known = db.rawQuery("SELECT 1 FROM practices WHERE id = ?", arrayOf(s.practiceId)).use { it.moveToFirst() }
        if (!known) {
            val order = db.rawQuery("SELECT COALESCE(MAX(sort_order) + 1, 0) FROM practices", null).use { c -> c.moveToFirst(); c.getInt(0) }
            val practice = Catalogue.builtIn.firstOrNull { it.id == s.practiceId }
                ?: Practice(s.practiceId, practiceName ?: s.practiceId, null, PracticeGroup.AnyTime, null, allowStreakOnly = true, isCustom = true)
            upsert(db, TrackedPractice(practice, wantsStreakOnly = practice.streakOnlyByDefault, sortOrder = order))
        }
        val values = ContentValues().apply {
            put("practice_id", s.practiceId)
            put("amount", s.amount)
            put("started_at", s.startedAt.toEpochMilli())
            put("start_exact", s.startExact)
            put("time_zone", s.zoneId)
            put("chosen_day", s.chosenDay?.toString())
            put("logged_at", s.loggedAt.toEpochMilli())
            put("correction", s.correction.bit)
            put("updated_at", record.updatedAt.syncMillis())
            put("deleted_at", record.deletedAt?.syncMillis())
            put("dirty", 0)
        }
        if (local == null) {
            values.put("id", id)
            db.insertOrThrow("sessions", null, values)
        } else {
            db.update("sessions", values, "id = ?", arrayOf(id))
        }
        true
    }

    override suspend fun applyRemoteDeletion(id: UUID, updatedAt: Instant, deletedAt: Instant, generation: Int): Boolean = writeFor(generation) { db ->
        // A pending row is left alone, as in applyRemote.
        val local = db.rawQuery("SELECT updated_at FROM sessions WHERE id = ? AND pending_until IS NULL", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) (if (c.isNull(0)) 0L else c.getLong(0)) else null
        }
        if (local == null || local >= updatedAt.syncMillis()) return@writeFor false
        db.execSQL("UPDATE sessions SET deleted_at = ?, updated_at = ?, dirty = 0 WHERE id = ?",
            arrayOf<Any>(deletedAt.syncMillis(), updatedAt.syncMillis(), id.toString()))
        true
    }

    override suspend fun customNames(): Map<String, String> =
        snapshot.value.practices.filter { it.practice.isCustom }.associate { it.id to it.practice.name }

    // Practice records (docs/crypto.md in duongondro-api, Practice record)

    private class RecordRow(val id: String, val settingsAt: Long, val changedAt: Long, val recordAt: Long?)

    private fun recordRow(c: Cursor) = RecordRow(
        c.str("id")!!, c.long("settings_at"), c.long("changed_at"),
        c.getColumnIndexOrThrow("record_at").let { if (c.isNull(it)) null else c.getLong(it) },
    )

    /** This phone's state of a practice as a record, without its time; null if it does not track it. */
    private fun localRecord(db: SQLiteDatabase, snap: Snapshot, practice: String): Pair<PracticeRecord, RecordRow>? {
        val p = snap.practices.firstOrNull { it.id == practice } ?: return null
        val row = db.rawQuery("SELECT id, settings_at, changed_at, record_at FROM practices WHERE id = ?", arrayOf(practice))
            .all(::recordRow).firstOrNull() ?: return null
        return PracticeRecord.of(p, snap.seeds.firstOrNull { it.practiceId == practice }, row.settingsAt) to row
    }

    override suspend fun dirtyPracticeRecords(): List<DirtyRecord> = query { db ->
        val snap = read(db)
        db.rawQuery("SELECT id, settings_at, changed_at, record_at FROM practices WHERE dirty = 1 ORDER BY sort_order, id", null)
            .all(::recordRow)
            .mapNotNull { row -> localRecord(db, snap, row.id)?.let { (record, r) -> DirtyRecord(record, r.changedAt, r.recordAt) } }
    }

    override suspend fun markRecordSynced(practice: String, changedAt: Long, updatedAt: Long, generation: Int) = write(generation) { db ->
        db.execSQL("UPDATE practices SET record_at = MAX(COALESCE(record_at, 0), ?) WHERE id = ?", arrayOf<Any>(updatedAt, practice))
        db.execSQL("UPDATE practices SET dirty = 0 WHERE id = ? AND changed_at = ?", arrayOf<Any>(practice, changedAt))
    }

    override suspend fun applyRemoteRecord(record: PracticeRecord, generation: Int): Boolean = writeFor(generation) { db ->
        val local = localRecord(db, read(db), record.practice)
        val merged = if (local == null) record else PracticeRecords.merge(local.first, record)
        val changed = local == null || merged.content != local.first.content
        if (changed) writeRecord(db, merged)
        db.execSQL("UPDATE practices SET record_at = MAX(COALESCE(record_at, 0), ?) WHERE id = ?", arrayOf<Any>(record.updatedAt, record.practice))
        if (merged.content == record.content) {
            // The server holds exactly this state now.
            db.execSQL("UPDATE practices SET dirty = 0 WHERE id = ?", arrayOf(record.practice))
        } else {
            // This phone knew more: the merge goes up on the next push.
            db.execSQL("UPDATE practices SET dirty = 1, changed_at = ? WHERE id = ?", arrayOf<Any>(nextPracticeStamp(db, record.practice), record.practice))
        }
        changed
    }

    /** Writes a merged record into the practice and its seed, adding the practice if this phone does not track it. */
    private fun writeRecord(db: SQLiteDatabase, r: PracticeRecord) {
        val known = snapshotPractice(db, r.practice)
        val base = known ?: Catalogue.builtIn.firstOrNull { it.id == r.practice }
            ?: Practice(r.practice, r.practiceName ?: r.practice, null, PracticeGroup.AnyTime, null, allowStreakOnly = true, isCustom = true)
        val practice = base.copy(
            name = if (base.isCustom) r.practiceName ?: base.name else base.name,
            target = r.target?.takeIf { it > 0 },
            malaSize = r.malaSize?.takeIf { it > 0 },
        )
        upsert(db, TrackedPractice(practice, wantsStreakOnly = r.streakOnly, openingCount = r.openingCount,
            archived = r.archived, sortOrder = r.order), settingsAt = r.settingsAt)
        val seed = r.seed?.streakSeed(r.practice) ?: return
        db.insertWithOnConflict("streak_seeds", null, ContentValues().apply {
            put("practice_id", seed.practiceId)
            put("days", seed.days)
            put("longest", seed.longest)
            put("last_day", seed.lastDay.toString())
            put("time_zone", seed.zoneId)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun snapshotPractice(db: SQLiteDatabase, id: String): Practice? =
        read(db).practices.firstOrNull { it.id == id }?.practice

    /** When a practice changes: now, but always after its last change, so a push marks it clean only if nothing changed since. */
    private fun nextPracticeStamp(db: SQLiteDatabase, id: String): Long {
        val now = clock().syncMillis()
        val last = db.rawQuery("SELECT changed_at FROM practices WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
        return if (last != null && last >= now) last + 1 else now
    }

    private fun syncRecord(c: Cursor): SyncRecord {
        val session = sessionOf(c)
        val updated = c.getColumnIndexOrThrow("updated_at").let { if (c.isNull(it)) session.loggedAt.toEpochMilli() else c.getLong(it) }
        val deleted = c.getColumnIndexOrThrow("deleted_at").let { if (c.isNull(it)) null else Instant.ofEpochMilli(c.getLong(it)) }
        return SyncRecord(session, Instant.ofEpochMilli(updated), deleted)
    }

    private fun sessionOf(c: Cursor) = Session(
        id = UUID.fromString(c.str("id")), practiceId = c.str("practice_id")!!, amount = c.int("amount") ?: 0,
        startedAt = Instant.ofEpochMilli(c.long("started_at")), startExact = c.int("start_exact") == 1,
        zoneId = c.str("time_zone")!!, chosenDay = c.str("chosen_day")?.let(::parseCivilDate),
        loggedAt = Instant.ofEpochMilli(c.long("logged_at")),
        correction = c.int("correction") == 1,
    )

    /**
     * Update, then insert if nothing matched. Not `ON CONFLICT DO UPDATE`, which
     * needs SQLite 3.24 (API 28 and 29 ship 3.22), and not REPLACE, which would
     * delete the row and cascade to its sessions.
     */
    private fun upsert(db: SQLiteDatabase, p: TrackedPractice, edited: Boolean = false, settingsAt: Long? = null) {
        val q = p.practice
        // A change by hand stamps the settings time when a setting differs from the
        // stored row (docs/crypto.md, Practice record); a merged record brings its own.
        val stamp = settingsAt ?: if (edited) {
            val stored = read(db).practices.firstOrNull { it.id == q.id }
            if (stored == null || stored.settingsDiffer(p)) clock().syncMillis() else null
        } else null
        val values = ContentValues().apply {
            put("name", q.name)
            put("second_name", q.secondName)
            put("grp", q.group.wire)
            put("target", q.target)
            put("streak_only_allowed", q.streakOnlyAllowed)
            put("streak_only", p.streakOnly)
            put("mala_size", q.malaSize)
            put("is_custom", q.isCustom)
            put("opening_count", p.openingCount)
            put("archived", p.archived)
            put("sort_order", p.sortOrder)
            put("dirty", 1)
            put("changed_at", nextPracticeStamp(db, q.id))
            stamp?.let { put("settings_at", it) }
        }
        if (db.update("practices", values, "id = ?", arrayOf(q.id)) == 0) {
            values.put("id", q.id)
            db.insertOrThrow("practices", null, values)
        }
    }

    private fun savePreferences(db: SQLiteDatabase, p: Preferences) {
        db.insertWithOnConflict("preferences", null, ContentValues().apply {
            put("id", 1)
            put("onboarded", p.onboarded)
            put("finished_short_refuge", p.finishedShortRefuge)
            put("finished_ngondro", p.finishedNgondro)
            put("mala_size", p.malaSize)
            put("reminder_minutes", p.reminderMinutes)
            put("discreet_notifications", p.discreetNotifications)
            put("usual_time_nudge", p.usualTimeNudge)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun read(db: SQLiteDatabase): Snapshot {
        val practices = db.rawQuery("SELECT * FROM practices ORDER BY sort_order, id", null).all { c ->
            val stored = Practice(
                id = c.str("id")!!, name = c.str("name")!!, secondName = c.str("second_name"),
                group = PracticeGroup.entries.firstOrNull { it.wire == c.str("grp") } ?: PracticeGroup.AnyTime,
                target = c.int("target"), allowStreakOnly = c.int("streak_only_allowed") == 1,
                malaSize = c.int("mala_size"), isCustom = c.int("is_custom") == 1,
            )
            // Whether a built-in may be streak-only follows the catalogue, so a change
            // in an update reaches practices already tracked.
            val current = Catalogue.builtIn.firstOrNull { it.id == stored.id && !stored.isCustom }
            TrackedPractice(
                if (current == null) stored else stored.copy(allowStreakOnly = current.streakOnlyAllowed),
                wantsStreakOnly = c.int("streak_only") == 1, openingCount = c.int("opening_count") ?: 0,
                archived = c.int("archived") == 1, sortOrder = c.int("sort_order") ?: 0,
            )
        }
        val sessions = db.rawQuery("SELECT * FROM sessions WHERE deleted_at IS NULL ORDER BY started_at, id", null).all(::sessionOf)
        val seeds = db.rawQuery("SELECT * FROM streak_seeds ORDER BY practice_id", null).all { c ->
            StreakSeed(c.str("practice_id")!!, c.int("days") ?: 0, c.int("longest"),
                parseCivilDate(c.str("last_day")!!) ?: LocalDate.of(1970, 1, 1), c.str("time_zone")!!)
        }
        val prefs = db.rawQuery("SELECT * FROM preferences WHERE id = 1", null).all { c ->
            Preferences(
                onboarded = c.int("onboarded") == 1, finishedShortRefuge = c.int("finished_short_refuge") == 1,
                finishedNgondro = c.int("finished_ngondro") == 1, malaSize = c.int("mala_size") ?: 108,
                reminderMinutes = c.int("reminder_minutes"), discreetNotifications = c.int("discreet_notifications") == 1,
                usualTimeNudge = c.int("usual_time_nudge") == 1,
            )
        }.firstOrNull() ?: Preferences()
        val public = db.rawQuery("SELECT practice_id FROM public_streaks", null).all { it.getString(0) }.toSet()
        val pending = db.rawQuery("SELECT id, pending_until FROM sessions WHERE pending_until IS NOT NULL AND deleted_at IS NULL", null)
            .all { c -> UUID.fromString(c.str("id")) to Instant.ofEpochMilli(c.long("pending_until")) }.toMap()
        return Snapshot(practices, sessions, seeds, prefs, public, pending)
    }

    /** Table names, for the test that every table is exported and erased. */
    internal fun tables(): List<String> = helper.readableDatabase
        .rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata' ORDER BY name", null)
        .all { it.getString(0) }

    fun close() = helper.close()

    private class Helper(context: Context, name: String?) : SQLiteOpenHelper(context, name, null, VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
            db.enableWriteAheadLogging()
            // Deleted content is overwritten with zeros, not left in free pages.
            db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
        }

        /**
         * Plain SQL, as on iOS. Never edit a version that has shipped: add one in
         * onUpgrade. `dirty` marks rows changed since the server last acknowledged
         * them; every row starts dirty, so a local-mode user who signs up later
         * pushes everything once.
         */
        override fun onCreate(db: SQLiteDatabase) {
            listOf(
                """
                CREATE TABLE practices (
                    id                  TEXT PRIMARY KEY NOT NULL,
                    name                TEXT NOT NULL,
                    second_name         TEXT,
                    grp                 TEXT NOT NULL,
                    target              INTEGER,
                    streak_only_allowed INTEGER NOT NULL,
                    streak_only         INTEGER NOT NULL DEFAULT 0,
                    mala_size           INTEGER,
                    is_custom           INTEGER NOT NULL DEFAULT 0,
                    opening_count       INTEGER NOT NULL DEFAULT 0,
                    archived            INTEGER NOT NULL DEFAULT 0,
                    sort_order          INTEGER NOT NULL DEFAULT 0,
                    dirty               INTEGER NOT NULL DEFAULT 1
                )""",
                """
                CREATE TABLE sessions (
                    id          TEXT PRIMARY KEY NOT NULL,
                    practice_id TEXT NOT NULL REFERENCES practices (id) ON DELETE CASCADE,
                    amount      INTEGER NOT NULL CHECK (amount >= 0),
                    started_at  INTEGER NOT NULL,
                    start_exact INTEGER NOT NULL,
                    time_zone   TEXT NOT NULL,
                    chosen_day  TEXT,
                    logged_at   INTEGER NOT NULL,
                    dirty       INTEGER NOT NULL DEFAULT 1
                )""",
                "CREATE INDEX sessions_practice ON sessions (practice_id, started_at)",
                """
                CREATE TABLE streak_seeds (
                    practice_id TEXT PRIMARY KEY NOT NULL REFERENCES practices (id) ON DELETE CASCADE,
                    days        INTEGER NOT NULL,
                    longest     INTEGER,
                    last_day    TEXT NOT NULL,
                    time_zone   TEXT NOT NULL,
                    dirty       INTEGER NOT NULL DEFAULT 1
                )""",
                """
                CREATE TABLE preferences (
                    id                     INTEGER PRIMARY KEY CHECK (id = 1),
                    onboarded              INTEGER NOT NULL,
                    finished_short_refuge  INTEGER NOT NULL,
                    finished_ngondro       INTEGER NOT NULL,
                    mala_size              INTEGER NOT NULL,
                    reminder_minutes       INTEGER,
                    discreet_notifications INTEGER NOT NULL
                )""",
            ).forEach { db.execSQL(it.trimIndent()) }
            onUpgrade(db, 1, VERSION)
        }

        /**
         * Version 2, sync: when each session last changed (Unix milliseconds; the
         * logging time for rows from before), its deletion mark, and the account
         * this phone syncs with.
         */
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) listOf(
                "ALTER TABLE sessions ADD COLUMN updated_at INTEGER",
                "UPDATE sessions SET updated_at = logged_at",
                "ALTER TABLE sessions ADD COLUMN deleted_at INTEGER",
                """
                CREATE TABLE sync_state (
                    id          INTEGER PRIMARY KEY CHECK (id = 1),
                    user_id     TEXT NOT NULL,
                    key_version INTEGER NOT NULL,
                    cursor      TEXT
                )""",
            ).forEach { db.execSQL(it.trimIndent()) }
            // Version 3: friends' identity keys as an invitation proved them (iOS's friends table, pins only).
            if (oldVersion < 3) db.execSQL(
                """
                CREATE TABLE friend_pins (
                    user_id      TEXT PRIMARY KEY NOT NULL,
                    identity_pk  BLOB NOT NULL,
                    display_name TEXT NOT NULL,
                    pinned_at    INTEGER NOT NULL
                )""".trimIndent(),
            )
            // Version 4, public streaks: a pin outlives the server's list (`listed` 0
            // once dropped; only this person's unfriend or block forgets it), the
            // highest streak seq seen per friend and practice (no replays), and the
            // practices whose streak friends see, with the seq last published.
            if (oldVersion < 4) listOf(
                "ALTER TABLE friend_pins ADD COLUMN listed INTEGER NOT NULL DEFAULT 1",
                """
                CREATE TABLE friend_seqs (
                    user_id  TEXT NOT NULL,
                    practice TEXT NOT NULL,
                    seq      INTEGER NOT NULL,
                    PRIMARY KEY (user_id, practice)
                )""",
                """
                CREATE TABLE public_streaks (
                    practice_id TEXT PRIMARY KEY NOT NULL REFERENCES practices (id) ON DELETE CASCADE,
                    seq         INTEGER NOT NULL DEFAULT 0
                )""",
            ).forEach { db.execSQL(it.trimIndent()) }
            // Version 5: "Nudge at my usual time", off until turned on.
            if (oldVersion < 5) db.execSQL("ALTER TABLE preferences ADD COLUMN usual_time_nudge INTEGER NOT NULL DEFAULT 0")
            // Version 6: a session in its undo window is written at once, pending
            // until the window closes (Unix milliseconds); NULL is final, as every
            // row from before. Pending rows are never pushed, and Undo deletes them.
            if (oldVersion < 6) db.execSQL("ALTER TABLE sessions ADD COLUMN pending_until INTEGER")
            // Version 7, corrections (design decision 34): a correction's amount is the
            // change to the count and may be negative, so the table is rebuilt without
            // the old CHECK (SQLite cannot drop one), with a `correction` flag.
            if (oldVersion < 7) listOf(
                """
                CREATE TABLE sessions_v7 (
                    id            TEXT PRIMARY KEY NOT NULL,
                    practice_id   TEXT NOT NULL REFERENCES practices (id) ON DELETE CASCADE,
                    amount        INTEGER NOT NULL,
                    started_at    INTEGER NOT NULL,
                    start_exact   INTEGER NOT NULL,
                    time_zone     TEXT NOT NULL,
                    chosen_day    TEXT,
                    logged_at     INTEGER NOT NULL,
                    dirty         INTEGER NOT NULL DEFAULT 1,
                    updated_at    INTEGER,
                    deleted_at    INTEGER,
                    pending_until INTEGER,
                    correction    INTEGER NOT NULL DEFAULT 0,
                    CHECK (amount >= 0 OR correction = 1)
                )""",
                """
                INSERT INTO sessions_v7 (id, practice_id, amount, started_at, start_exact, time_zone, chosen_day,
                    logged_at, dirty, updated_at, deleted_at, pending_until)
                SELECT id, practice_id, amount, started_at, start_exact, time_zone, chosen_day,
                    logged_at, dirty, updated_at, deleted_at, pending_until FROM sessions""",
                "DROP TABLE sessions",
                "ALTER TABLE sessions_v7 RENAME TO sessions",
                "CREATE INDEX sessions_practice ON sessions (practice_id, started_at)",
            ).forEach { db.execSQL(it.trimIndent()) }
            // Version 8, practice records (docs/crypto.md in duongondro-api): when a
            // setting was last changed by hand (0: before records existed), when the
            // practice last changed here at all, and the time of the record last sent
            // or applied. Every practice is dirty, so each phone sends what it holds once.
            if (oldVersion < 8) listOf(
                "ALTER TABLE practices ADD COLUMN settings_at INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE practices ADD COLUMN changed_at INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE practices ADD COLUMN record_at INTEGER",
                "UPDATE practices SET dirty = 1",
            ).forEach { db.execSQL(it) }
        }

        companion object {
            const val VERSION = 8
        }
    }
}

private val PracticeGroup.wire: String
    get() = when (this) {
        PracticeGroup.BeforeNgondro -> "beforeNgondro"
        PracticeGroup.Ngondro -> "ngondro"
        PracticeGroup.AfterNgondro -> "afterNgondro"
        PracticeGroup.AnyTime -> "anyTime"
    }

private val Boolean.bit: Int get() = if (this) 1 else 0

/** Whether a practice's settings (what a practice record's settingsAt covers) differ. */
private fun TrackedPractice.settingsDiffer(other: TrackedPractice): Boolean =
    (practice.isCustom && practice.name != other.practice.name) || practice.target != other.practice.target ||
        practice.malaSize != other.practice.malaSize || streakOnly != other.streakOnly ||
        archived != other.archived || sortOrder != other.sortOrder

private fun <T> Cursor.all(row: (Cursor) -> T): List<T> = use { c -> buildList { while (c.moveToNext()) add(row(c)) } }
private fun Cursor.str(col: String): String? = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getString(it) }
private fun Cursor.int(col: String): Int? = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getInt(it) }
private fun Cursor.long(col: String): Long = getLong(getColumnIndexOrThrow(col))

