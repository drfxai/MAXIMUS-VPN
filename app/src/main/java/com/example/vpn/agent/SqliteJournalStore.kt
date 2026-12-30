package com.example.vpn.agent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * The agent's journal on disk: its own SQLite file (`maximus_agent.db`, WAL), separate from the app's Room database so a
 * Room migration can never touch it. Append-only ([JournalStore]):
 *
 * - `events` takes INSERTs only; there is no UPDATE of a row anywhere in this class;
 * - the one statement that removes rows is in [moveToArchive], inside a transaction that first re-reads the rows and
 *   checks the [ArchiveReceipt] (count + CRC32 of their canonical lines, produced by [JournalArchiver] after the gzip
 *   segment was written and read back) and records every moved uid in `archived`; any mismatch rolls back;
 * - [onUpgrade] only adds; it never drops a table (there is no destructive fallback).
 */
class SqliteJournalStore(context: Context, name: String = DB_NAME) :
    SQLiteOpenHelper(context.applicationContext, name, null, SCHEMA), JournalStore {

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS events (seq INTEGER PRIMARY KEY AUTOINCREMENT, uid TEXT NOT NULL UNIQUE, at INTEGER NOT NULL, " +
            "type TEXT NOT NULL, network TEXT NOT NULL DEFAULT '', arm TEXT, config TEXT, ok INTEGER, kbps INTEGER, latency INTEGER, " +
            "reason TEXT, detail TEXT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS events_network_at ON events(network, at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS archived (uid TEXT PRIMARY KEY, seq INTEGER NOT NULL, segment TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Additive only: future columns are ALTER TABLE ... ADD COLUMN. Never DROP.
        onCreate(db)
    }

    @Synchronized
    override fun append(event: AgentEvent): Long {
        val db = writableDatabase
        existingSeq(db, event.uid)?.let { return it }
        val v = ContentValues().apply {
            put("uid", event.uid); put("at", event.at); put("type", event.type.code); put("network", event.network)
            put("arm", event.arm); put("config", event.config)
            event.ok?.let { put("ok", if (it) 1 else 0) } ?: putNull("ok")
            put("kbps", event.kbps); put("latency", event.latencyMs); put("reason", event.reason); put("detail", event.detail)
        }
        return db.insertOrThrow("events", null, v)
    }

    private fun existingSeq(db: SQLiteDatabase, uid: String): Long? {
        db.rawQuery("SELECT seq FROM events WHERE uid = ?", arrayOf(uid)).use { if (it.moveToFirst()) return it.getLong(0) }
        db.rawQuery("SELECT seq FROM archived WHERE uid = ?", arrayOf(uid)).use { if (it.moveToFirst()) return it.getLong(0) }
        return null
    }

    @Synchronized
    override fun contains(uid: String): Boolean = existingSeq(readableDatabase, uid) != null

    @Synchronized
    override fun count(): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM events", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    /** Live pages only (freed pages are reused by later inserts, so the file does not grow while rows move out). */
    @Synchronized
    override fun sizeBytes(): Long {
        val db = readableDatabase
        fun pragma(name: String) = db.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        return (pragma("page_count") - pragma("freelist_count")).coerceAtLeast(0) * pragma("page_size")
    }

    @Synchronized
    override fun scan(afterSeq: Long, limit: Int): List<AgentEvent> =
        query("SELECT * FROM events WHERE seq > ? ORDER BY seq ASC LIMIT ?", arrayOf(afterSeq.toString(), limit.toString()))

    @Synchronized
    override fun recent(limit: Int): List<AgentEvent> =
        query("SELECT * FROM events ORDER BY seq DESC LIMIT ?", arrayOf(limit.toString()))

    private fun query(sql: String, args: Array<String>): List<AgentEvent> {
        val out = mutableListOf<AgentEvent>()
        readableDatabase.rawQuery(sql, args).use { c ->
            val iSeq = c.getColumnIndexOrThrow("seq"); val iUid = c.getColumnIndexOrThrow("uid"); val iAt = c.getColumnIndexOrThrow("at")
            val iType = c.getColumnIndexOrThrow("type"); val iNet = c.getColumnIndexOrThrow("network"); val iArm = c.getColumnIndexOrThrow("arm")
            val iCfg = c.getColumnIndexOrThrow("config"); val iOk = c.getColumnIndexOrThrow("ok"); val iK = c.getColumnIndexOrThrow("kbps")
            val iL = c.getColumnIndexOrThrow("latency"); val iR = c.getColumnIndexOrThrow("reason"); val iD = c.getColumnIndexOrThrow("detail")
            while (c.moveToNext()) {
                out += AgentEvent(
                    uid = c.getString(iUid), at = c.getLong(iAt), type = AgentEvent.Type.byCode(c.getString(iType)),
                    network = c.getString(iNet) ?: "", arm = c.getStringOrNull(iArm), config = c.getStringOrNull(iCfg),
                    ok = if (c.isNull(iOk)) null else c.getInt(iOk) != 0,
                    kbps = if (c.isNull(iK)) null else c.getLong(iK), latencyMs = if (c.isNull(iL)) null else c.getLong(iL),
                    reason = c.getStringOrNull(iR), detail = c.getStringOrNull(iD), seq = c.getLong(iSeq))
            }
        }
        return out
    }

    private fun android.database.Cursor.getStringOrNull(i: Int): String? = if (isNull(i)) null else getString(i)

    @Synchronized
    override fun moveToArchive(receipt: ArchiveReceipt): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val rows = query("SELECT * FROM events WHERE seq BETWEEN ? AND ? ORDER BY seq ASC",
                arrayOf(receipt.firstSeq.toString(), receipt.lastSeq.toString()))
            if (rows.isEmpty() || rows.size != receipt.count || crcOf(rows) != receipt.crc) return 0
            rows.forEach { r ->
                db.insertWithOnConflict("archived", null, ContentValues().apply {
                    put("uid", r.uid); put("seq", r.seq); put("segment", receipt.segment)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            val moved = db.delete("events", "seq BETWEEN ? AND ?", arrayOf(receipt.firstSeq.toString(), receipt.lastSeq.toString()))
            if (moved != rows.size) return 0
            db.setTransactionSuccessful()
            return moved
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        const val DB_NAME = "maximus_agent.db"
        const val SCHEMA = 1
    }
}
