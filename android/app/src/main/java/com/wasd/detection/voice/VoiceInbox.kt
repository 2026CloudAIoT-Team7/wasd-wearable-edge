package com.wasd.detection.voice

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest
import org.json.JSONArray

internal data class VoiceJob(val id: String, val text: String, val attempts: Int)

/** Records are committed before replying to the C6. */
internal class VoiceInbox private constructor(context: Context) : SQLiteOpenHelper(context, "voice-inbox.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE utterances (
            scope TEXT NOT NULL, id TEXT NOT NULL, transcript TEXT NOT NULL,
            state TEXT NOT NULL, message TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
            due INTEGER NOT NULL DEFAULT 0, pcm BLOB, audio_hash BLOB, PRIMARY KEY (scope, id))""")
        db.execSQL("CREATE INDEX voice_due ON utterances(scope, state, due)")
        createChoicesTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE utterances ADD COLUMN pcm BLOB")
            db.execSQL("ALTER TABLE utterances ADD COLUMN audio_hash BLOB")
        }
        if (oldVersion < 3) createChoicesTable(db)
    }

    private fun createChoicesTable(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE destination_choices (
            scope TEXT PRIMARY KEY, query TEXT NOT NULL, places TEXT NOT NULL, selected_index INTEGER)""")
    }

    fun receive(scope: String, record: Recording): Boolean {
        val db = writableDatabase
        val hash = MessageDigest.getInstance("SHA-256").digest(record.pcm)
        db.beginTransaction()
        try {
            val oldHash = db.rawQuery("SELECT audio_hash FROM utterances WHERE scope=? AND id=?",
                arrayOf(scope, record.id)).use { if (it.moveToFirst()) it.getBlob(0) else null }
            if (oldHash != null) return MessageDigest.isEqual(oldHash, hash)
            val pending = db.rawQuery("SELECT COUNT(*) FROM utterances WHERE scope=? AND pcm IS NOT NULL",
                arrayOf(scope)).use { it.moveToFirst(); it.getInt(0) }
            if (pending >= 8) return false
            val values = ContentValues().apply {
                put("scope", scope)
                put("id", record.id)
                put("transcript", "")
                put("state", "stt_pending")
                put("message", "녹음을 받았습니다. 음성 인식을 시작합니다.")
                put("pcm", record.pcm)
                put("audio_hash", hash)
            }
            db.insertOrThrow("utterances", null, values)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun nextRecording(scope: String): Recording? = readableDatabase.rawQuery(
        "SELECT id, pcm FROM utterances WHERE scope=? AND state='stt_pending' ORDER BY rowid LIMIT 1",
        arrayOf(scope)).use { if (it.moveToFirst()) Recording(it.getString(0), it.getBlob(1)) else null }

    fun startTranscription(scope: String, id: String) {
        writableDatabase.execSQL("UPDATE utterances SET state='stt_running' WHERE scope=? AND id=?", arrayOf(scope, id))
    }

    fun finishTranscription(scope: String, id: String, text: String, state: String, message: String,
                            choices: DestinationChoices?) = commit { db ->
        val values = ContentValues().apply {
            put("transcript", text)
            put("state", state)
            put("message", message)
            putNull("pcm")
        }
        if (state == "pending" || state == "retry_input") {
            db.execSQL("UPDATE utterances SET state='superseded' WHERE scope=? AND state IN ('pending', 'waiting_location', 'search_error')",
                arrayOf(scope))
        }
        db.update("utterances", values, "scope=? AND id=?", arrayOf(scope, id))
        storeChoices(db, scope, choices)
    }

    fun recoverTranscriptions(scope: String) {
        writableDatabase.execSQL("""UPDATE utterances SET state='stt_error', pcm=NULL,
            message='음성 인식이 중단됐습니다. 버튼을 다시 눌러 말씀해 주세요.'
            WHERE scope=? AND state='stt_running'""", arrayOf(scope))
    }

    fun latest(scope: String): String? =
        readableDatabase.rawQuery("SELECT message FROM utterances WHERE scope=? ORDER BY rowid DESC LIMIT 1",
            arrayOf(scope)).use { if (it.moveToFirst()) it.getString(0) else null }

    fun choices(scope: String): DestinationChoices? = readableDatabase.rawQuery(
        "SELECT query, places, selected_index FROM destination_choices WHERE scope=?", arrayOf(scope)).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        DestinationChoices(cursor.getString(0), DestinationSearch.readCandidates(JSONArray(cursor.getString(1))),
            if (cursor.isNull(2)) null else cursor.getInt(2))
    }

    fun completeSearch(scope: String, job: VoiceJob, message: String, choices: DestinationChoices?) = commit { db ->
        storeChoices(db, scope, choices)
        update(scope, job, "done", message, job.attempts + 1)
    }

    private fun storeChoices(db: SQLiteDatabase, scope: String, choices: DestinationChoices?) {
        if (choices == null) {
            db.delete("destination_choices", "scope=?", arrayOf(scope))
            return
        }
        val values = ContentValues().apply {
            put("scope", scope)
            put("query", choices.query)
            put("places", JSONArray(choices.places.map(DestinationCandidate::toJson)).toString())
            put("selected_index", choices.selectedIndex)
        }
        check(db.insertWithOnConflict("destination_choices", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    private inline fun commit(write: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            write(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun due(scope: String): List<VoiceJob> =
        readableDatabase.rawQuery("""SELECT id, transcript, attempts FROM utterances
            WHERE scope=? AND state IN ('pending', 'waiting_location') AND due<=? ORDER BY rowid LIMIT 4""",
            arrayOf(scope, System.currentTimeMillis().toString())).use { cursor ->
            buildList { while (cursor.moveToNext()) add(VoiceJob(cursor.getString(0), cursor.getString(1), cursor.getInt(2))) }
        }

    fun update(scope: String, job: VoiceJob, state: String, message: String, attempts: Int, delayMs: Long = 0) {
        val values = ContentValues().apply {
            put("state", state)
            put("message", message)
            put("attempts", attempts)
            put("due", System.currentTimeMillis() + delayMs)
        }
        writableDatabase.update("utterances", values, "scope=? AND id=?", arrayOf(scope, job.id))
    }

    fun retry(scope: String) {
        writableDatabase.execSQL("""UPDATE utterances SET state='pending', attempts=0, due=0
            WHERE rowid = (SELECT rowid FROM utterances WHERE scope=?
               AND state IN ('pending', 'waiting_location', 'search_error') ORDER BY rowid DESC LIMIT 1)""", arrayOf(scope))
    }

    fun resumeLocationSearches(scope: String) {
        writableDatabase.execSQL("UPDATE utterances SET due=0 WHERE scope=? AND state='waiting_location'", arrayOf(scope))
    }

    companion object {
        @Volatile private var instance: VoiceInbox? = null
        fun get(context: Context): VoiceInbox = instance ?: synchronized(this) {
            instance ?: VoiceInbox(context.applicationContext).also { instance = it }
        }
    }
}
