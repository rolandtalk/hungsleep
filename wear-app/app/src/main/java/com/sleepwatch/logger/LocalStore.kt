package com.sleepwatch.logger

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

data class StoredEpoch(
    val id: Long,
    val record: EpochRecord,
    val synced: Boolean = false
)

data class CollectedSummary(
    val totalEpochs: Int,
    val syncedEpochs: Int,
    val pendingEpochs: Int,
    val onBodyEpochs: Int,
    val hrMin: Double?,
    val hrAvg: Double?,
    val hrMax: Double?,
    val firstTsMs: Long?,
    val lastTsMs: Long?
)

class LocalStore(context: Context) : SQLiteOpenHelper(context, "sleep_logger.db", null, 2) {

    private val rawDir = File(context.filesDir, "raw_sessions").apply { mkdirs() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS epochs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts_start_ms INTEGER NOT NULL UNIQUE,
                ts_end_ms INTEGER NOT NULL,
                enmo_mg REAL NOT NULL,
                acc_std_mg REAL NOT NULL,
                angle_z_deg REAL NOT NULL,
                angle_z_change_deg REAL NOT NULL,
                hr_mean REAL,
                hr_min REAL,
                hr_max REAL,
                hr_samples INTEGER NOT NULL,
                on_body INTEGER NOT NULL,
                acc_samples INTEGER NOT NULL,
                hrv_rmssd_ms REAL,
                hrv_sdnn_ms REAL,
                ibi_samples INTEGER NOT NULL DEFAULT 0,
                synced INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_epochs_synced ON epochs(synced, ts_start_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val cols = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(epochs)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0) cols.add(c.getString(nameIdx))
                }
            }
            if ("hrv_rmssd_ms" !in cols) {
                db.execSQL("ALTER TABLE epochs ADD COLUMN hrv_rmssd_ms REAL")
            }
            if ("hrv_sdnn_ms" !in cols) {
                db.execSQL("ALTER TABLE epochs ADD COLUMN hrv_sdnn_ms REAL")
            }
            if ("ibi_samples" !in cols) {
                db.execSQL("ALTER TABLE epochs ADD COLUMN ibi_samples INTEGER NOT NULL DEFAULT 0")
            }
        }
    }

    fun insertEpoch(rec: EpochRecord) {
        val cv = ContentValues().apply {
            put("ts_start_ms", rec.tsStartMs)
            put("ts_end_ms", rec.tsEndMs)
            put("enmo_mg", rec.enmoMg)
            put("acc_std_mg", rec.accStdMg)
            put("angle_z_deg", rec.angleZDeg)
            put("angle_z_change_deg", rec.angleZChangeDeg)
            if (rec.hrMean != null) put("hr_mean", rec.hrMean) else putNull("hr_mean")
            if (rec.hrMin != null) put("hr_min", rec.hrMin) else putNull("hr_min")
            if (rec.hrMax != null) put("hr_max", rec.hrMax) else putNull("hr_max")
            put("hr_samples", rec.hrSamples)
            put("on_body", if (rec.onBody) 1 else 0)
            put("acc_samples", rec.accSamples)
            if (rec.hrvRmssdMs != null) put("hrv_rmssd_ms", rec.hrvRmssdMs) else putNull("hrv_rmssd_ms")
            if (rec.hrvSdnnMs != null) put("hrv_sdnn_ms", rec.hrvSdnnMs) else putNull("hrv_sdnn_ms")
            put("ibi_samples", rec.ibiSamples)
            put("synced", 0)
        }
        writableDatabase.insertWithOnConflict("epochs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getPendingEpochs(limit: Int = 500): List<StoredEpoch> {
        val out = mutableListOf<StoredEpoch>()
        readableDatabase.rawQuery(
            """
            SELECT id, ts_start_ms, ts_end_ms, enmo_mg, acc_std_mg, angle_z_deg,
                   angle_z_change_deg, hr_mean, hr_min, hr_max, hr_samples, on_body, acc_samples,
                   hrv_rmssd_ms, hrv_sdnn_ms, ibi_samples
            FROM epochs WHERE synced = 0 ORDER BY ts_start_ms ASC LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val rec = EpochRecord(
                    tsStartMs = c.getLong(1),
                    tsEndMs = c.getLong(2),
                    enmoMg = c.getDouble(3),
                    accStdMg = c.getDouble(4),
                    angleZDeg = c.getDouble(5),
                    angleZChangeDeg = c.getDouble(6),
                    hrMean = if (c.isNull(7)) null else c.getDouble(7),
                    hrMin = if (c.isNull(8)) null else c.getDouble(8),
                    hrMax = if (c.isNull(9)) null else c.getDouble(9),
                    hrSamples = c.getInt(10),
                    onBody = c.getInt(11) == 1,
                    accSamples = c.getInt(12),
                    hrvRmssdMs = if (c.isNull(13)) null else c.getDouble(13),
                    hrvSdnnMs = if (c.isNull(14)) null else c.getDouble(14),
                    ibiSamples = c.getInt(15)
                )
                out.add(StoredEpoch(c.getLong(0), rec))
            }
        }
        return out
    }

    fun markEpochsSynced(ids: List<Long>) {
        if (ids.isEmpty()) return
        val placeholders = ids.joinToString(",") { "?" }
        writableDatabase.execSQL(
            "UPDATE epochs SET synced = 1 WHERE id IN ($placeholders)",
            ids.map { it.toString() }.toTypedArray()
        )
        val cutoff = System.currentTimeMillis() - 14L * 24L * 3600L * 1000L
        writableDatabase.execSQL(
            "DELETE FROM epochs WHERE synced = 1 AND ts_start_ms < ?",
            arrayOf(cutoff.toString())
        )
    }

    fun countPendingEpochs(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM epochs WHERE synced = 0", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getCollectedSummary24h(): CollectedSummary {
        val since = System.currentTimeMillis() - 24L * 3600L * 1000L
        readableDatabase.rawQuery(
            """
            SELECT
                COUNT(*),
                SUM(CASE WHEN synced = 1 THEN 1 ELSE 0 END),
                SUM(CASE WHEN synced = 0 THEN 1 ELSE 0 END),
                SUM(CASE WHEN on_body = 1 THEN 1 ELSE 0 END),
                MIN(CASE WHEN on_body = 1 AND hr_mean IS NOT NULL THEN hr_mean END),
                AVG(CASE WHEN on_body = 1 AND hr_mean IS NOT NULL THEN hr_mean END),
                MAX(CASE WHEN on_body = 1 AND hr_mean IS NOT NULL THEN hr_mean END),
                MIN(ts_start_ms),
                MAX(ts_end_ms)
            FROM epochs
            WHERE ts_start_ms >= ?
            """.trimIndent(),
            arrayOf(since.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                return CollectedSummary(
                    totalEpochs = c.getInt(0),
                    syncedEpochs = if (c.isNull(1)) 0 else c.getInt(1),
                    pendingEpochs = if (c.isNull(2)) 0 else c.getInt(2),
                    onBodyEpochs = if (c.isNull(3)) 0 else c.getInt(3),
                    hrMin = if (c.isNull(4)) null else c.getDouble(4),
                    hrAvg = if (c.isNull(5)) null else c.getDouble(5),
                    hrMax = if (c.isNull(6)) null else c.getDouble(6),
                    firstTsMs = if (c.isNull(7)) null else c.getLong(7),
                    lastTsMs = if (c.isNull(8)) null else c.getLong(8)
                )
            }
        }
        return CollectedSummary(0, 0, 0, 0, null, null, null, null, null)
    }

    fun getRecentEpochs(limit: Int = 15): List<StoredEpoch> {
        val out = mutableListOf<StoredEpoch>()
        readableDatabase.rawQuery(
            """
            SELECT id, ts_start_ms, ts_end_ms, enmo_mg, acc_std_mg, angle_z_deg,
                   angle_z_change_deg, hr_mean, hr_min, hr_max, hr_samples, on_body, acc_samples,
                   hrv_rmssd_ms, hrv_sdnn_ms, ibi_samples, synced
            FROM epochs ORDER BY ts_start_ms DESC LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val rec = EpochRecord(
                    tsStartMs = c.getLong(1),
                    tsEndMs = c.getLong(2),
                    enmoMg = c.getDouble(3),
                    accStdMg = c.getDouble(4),
                    angleZDeg = c.getDouble(5),
                    angleZChangeDeg = c.getDouble(6),
                    hrMean = if (c.isNull(7)) null else c.getDouble(7),
                    hrMin = if (c.isNull(8)) null else c.getDouble(8),
                    hrMax = if (c.isNull(9)) null else c.getDouble(9),
                    hrSamples = c.getInt(10),
                    onBody = c.getInt(11) == 1,
                    accSamples = c.getInt(12),
                    hrvRmssdMs = if (c.isNull(13)) null else c.getDouble(13),
                    hrvSdnnMs = if (c.isNull(14)) null else c.getDouble(14),
                    ibiSamples = c.getInt(15)
                )
                out.add(StoredEpoch(c.getLong(0), rec, c.getInt(16) == 1))
            }
        }
        return out
    }

    fun getRawDir(): File = rawDir

    fun listCompletedRawFiles(activeFile: File?): List<File> {
        return rawDir.listFiles { f ->
            f.isFile && f.name.endsWith(".jsonl.gz") && f.length() > 0 && f != activeFile
        }?.sortedBy { it.name } ?: emptyList()
    }
}
