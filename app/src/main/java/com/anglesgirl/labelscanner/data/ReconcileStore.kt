package com.anglesgirl.labelscanner.data

import android.content.ContentValues
import android.content.Context
import com.anglesgirl.labelscanner.model.ReconcileMatcher

/**
 * 对单匹配会话持久化（vc71）：会话 / 应收行 / 已扫台存本地 SQLite
 * （与记录、台账同一 [LocalDatabase]，表在 onOpen 自愈补建）。
 * 每扫一台立即落库，中途退出/杀进程重进可恢复；确认签名时才由界面
 * 把每台写入库记录（RecordStore），确认前不入库、不会重复。
 */
object ReconcileStore {

    const val STATUS_OPEN = "open"
    const val STATUS_CONFIRMED = "confirmed"

    data class Session(
        val id: Long,
        val title: String,
        val trayCode: String,
        val status: String,
        val createdAt: Long,
        val confirmedAt: Long,
        val lineCount: Int = 0,
        val totalExpected: Int = 0,
        val totalReceived: Int = 0,
    ) {
        val confirmed: Boolean get() = status == STATUS_CONFIRMED
    }

    data class SessionData(
        val session: Session,
        val lines: List<ReconcileMatcher.Line>,
        val units: List<ReconcileMatcher.Unit>,
    )

    /** 新建会话并写入应收行（一个事务），返回会话 id。 */
    fun createSession(
        context: Context,
        title: String,
        trayCode: String,
        lines: List<ReconcileMatcher.Line>,
    ): Long {
        val db = LocalDatabase.get(context).writableDatabase
        db.beginTransaction()
        try {
            val id = db.insertOrThrow("reconcile_sessions", null, ContentValues().apply {
                put("title", title.trim())
                put("tray_code", trayCode.trim())
                put("status", STATUS_OPEN)
                put("created_at", System.currentTimeMillis())
                put("confirmed_at", 0L)
            })
            lines.forEachIndexed { idx, line ->
                db.insertOrThrow("reconcile_lines", null, ContentValues().apply {
                    put("session_id", id)
                    put("idx", idx)
                    put("material_code", line.normalizedMaterial)
                    put("description", line.description.trim())
                    put("expected", line.expected)
                    put("location", line.location.trim())
                })
            }
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    /** 全部会话（新在前），带行数/总台数/已收台数供列表显示进度。 */
    fun listSessions(context: Context): List<Session> {
        val db = LocalDatabase.get(context).readableDatabase
        val out = mutableListOf<Session>()
        db.rawQuery(
            """SELECT s.id, s.title, s.tray_code, s.status, s.created_at, s.confirmed_at,
                      (SELECT COUNT(*) FROM reconcile_lines l WHERE l.session_id = s.id),
                      (SELECT COALESCE(SUM(expected),0) FROM reconcile_lines l WHERE l.session_id = s.id),
                      (SELECT COUNT(*) FROM reconcile_units u WHERE u.session_id = s.id)
               FROM reconcile_sessions s ORDER BY s.id DESC""",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out += Session(
                    id = c.getLong(0), title = c.getString(1) ?: "",
                    trayCode = c.getString(2) ?: "", status = c.getString(3) ?: STATUS_OPEN,
                    createdAt = c.getLong(4), confirmedAt = c.getLong(5),
                    lineCount = c.getInt(6), totalExpected = c.getInt(7), totalReceived = c.getInt(8),
                )
            }
        }
        return out
    }

    fun loadSession(context: Context, id: Long): SessionData? {
        val session = listSessions(context).firstOrNull { it.id == id } ?: return null
        val db = LocalDatabase.get(context).readableDatabase
        val lines = mutableListOf<ReconcileMatcher.Line>()
        db.rawQuery(
            "SELECT material_code, description, expected, location FROM reconcile_lines WHERE session_id = ? ORDER BY idx",
            arrayOf(id.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                lines += ReconcileMatcher.Line(
                    materialCode = c.getString(0) ?: "",
                    description = c.getString(1) ?: "",
                    expected = c.getInt(2),
                    location = c.getString(3) ?: "",
                )
            }
        }
        val units = mutableListOf<ReconcileMatcher.Unit>()
        db.rawQuery(
            """SELECT serial_number, material_code, line_idx, production_date, ean69, model, scanned_at
               FROM reconcile_units WHERE session_id = ? ORDER BY scanned_at, serial_number""",
            arrayOf(id.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                units += ReconcileMatcher.Unit(
                    serialNumber = c.getString(0) ?: "",
                    materialCode = c.getString(1) ?: "",
                    lineIndex = c.getInt(2),
                    productionDate = c.getString(3) ?: "",
                    ean69 = c.getString(4) ?: "",
                    model = c.getString(5) ?: "",
                    scannedAt = c.getLong(6),
                )
            }
        }
        return SessionData(session, lines, units)
    }

    /** 计入一台立即落库（SN 主键防重复写入）。 */
    fun addUnit(context: Context, sessionId: Long, unit: ReconcileMatcher.Unit) {
        val db = LocalDatabase.get(context).writableDatabase
        db.insertWithOnConflict("reconcile_units", null, ContentValues().apply {
            put("session_id", sessionId)
            put("serial_number", unit.serialNumber)
            put("material_code", unit.materialCode)
            put("line_idx", unit.lineIndex)
            put("production_date", unit.productionDate)
            put("ean69", unit.ean69)
            put("model", unit.model)
            put("scanned_at", unit.scannedAt)
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun removeUnit(context: Context, sessionId: Long, serialNumber: String) {
        val db = LocalDatabase.get(context).writableDatabase
        db.delete(
            "reconcile_units", "session_id = ? AND serial_number = ?",
            arrayOf(sessionId.toString(), serialNumber),
        )
    }

    fun updateTrayCode(context: Context, sessionId: Long, trayCode: String) {
        val db = LocalDatabase.get(context).writableDatabase
        db.update(
            "reconcile_sessions",
            ContentValues().apply { put("tray_code", trayCode.trim()) },
            "id = ?", arrayOf(sessionId.toString()),
        )
    }

    /** 标记已确认（记录确认时间）；已确认的重复调用不改时间，防重复确认。 */
    fun markConfirmed(context: Context, sessionId: Long, confirmedAt: Long): Boolean {
        val db = LocalDatabase.get(context).writableDatabase
        val n = db.update(
            "reconcile_sessions",
            ContentValues().apply {
                put("status", STATUS_CONFIRMED)
                put("confirmed_at", confirmedAt)
            },
            "id = ? AND status <> ?", arrayOf(sessionId.toString(), STATUS_CONFIRMED),
        )
        return n > 0
    }

    /** 删除未完成会话（连同行与已扫台）；已确认会话不删，保留只读备查。 */
    fun deleteSession(context: Context, sessionId: Long): Boolean {
        val db = LocalDatabase.get(context).writableDatabase
        db.beginTransaction()
        try {
            val n = db.delete(
                "reconcile_sessions", "id = ? AND status <> ?",
                arrayOf(sessionId.toString(), STATUS_CONFIRMED),
            )
            if (n == 0) return false
            db.delete("reconcile_lines", "session_id = ?", arrayOf(sessionId.toString()))
            db.delete("reconcile_units", "session_id = ?", arrayOf(sessionId.toString()))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }
}
