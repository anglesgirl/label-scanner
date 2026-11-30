package com.anglesgirl.labelscanner.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.anglesgirl.labelscanner.SettingsActivity
import com.anglesgirl.labelscanner.model.LabelParser

/**
 * 非 WMS 清点本地仓库：SQLite 是工作副本，Turso 是远程存档。
 *
 * 离线优先：记数只写本地库，不联网也能用；联网时再把脏数据推到 Turso，
 * 拉取时只覆盖本地不脏的行 —— 顺序是先推后拉，推失败直接返回，
 * 绝不让一次拉取盖掉还没推上去的本地改动。
 *
 * 行粒度是（托盘号，物料编码，标签日期）→ 数量，三者合起来是主键：
 * 同一托盘可录多条不同物料，同一物料可录多条不同日期，每条各有自己的数量。
 * 数量永远是人工清点数，不从 OCR 或扫码取。
 *
 * 清点与台账互不干扰：只写 count_records，不动 ledger_stock 结存、
 * 不产生 ledger_movements 流水，就是独立的盘点记录，供事后核对。
 *
 * 删除走墓碑表：删本地行的同时记一条墓碑，同步时先把墓碑对应的远程行删掉，
 * 拉取时跳过墓碑里的行，否则删掉的行会在下次拉取时复活。
 *
 * 所有函数都是同步调用，调用方必须走 DbExecutor（后台线程）。
 */
object CountStore {

    /** 无日期标签的默认值（与 LabelParser.parse 无生产日期时一致）。 */
    const val DATE_UNKNOWN = "19000101"

    data class CountRow(
        val trayCode: String,
        val materialCode: String,
        val labelDate: String,
        val quantity: Int,
        val createdAt: Long,
        val dirty: Boolean = false,
    )

    // ---------------- 本地读 ----------------

    fun listCounts(context: Context, query: String = ""): List<CountRow> {
        val db = LocalDatabase.get(context).readableDatabase
        db.rawQuery(
            "SELECT tray_code, material_code, label_date, quantity, created_at, dirty " +
                "FROM count_records ORDER BY created_at DESC LIMIT 500",
            null,
        ).use { c ->
            val out = mutableListOf<CountRow>()
            while (c.moveToNext()) {
                val row = CountRow(
                    c.getString(0), c.getString(1), c.getString(2),
                    c.getInt(3), c.getLong(4), c.getInt(5) != 0,
                )
                if (query.isEmpty() || row.materialCode.contains(query) ||
                    row.trayCode.contains(query) || row.labelDate.contains(query)
                ) {
                    out += row
                }
            }
            return out
        }
    }

    fun listCountsByTray(context: Context, trayCode: String): List<CountRow> {
        val db = LocalDatabase.get(context).readableDatabase
        db.rawQuery(
            "SELECT tray_code, material_code, label_date, quantity, created_at, dirty " +
                "FROM count_records WHERE tray_code = ? ORDER BY created_at DESC LIMIT 100",
            arrayOf(trayCode),
        ).use { c ->
            val out = mutableListOf<CountRow>()
            while (c.moveToNext()) {
                out += CountRow(
                    c.getString(0), c.getString(1), c.getString(2),
                    c.getInt(3), c.getLong(4), c.getInt(5) != 0,
                )
            }
            return out
        }
    }

    // ---------------- 本地记数（事务） ----------------

    /**
     * 本地记一笔清点，只写本地库，不联网。
     * 同一（托盘，物料，日期）重复记数时覆盖数量（重新清点即以最新数为准），
     * 行主键不变，远程同步时按主键覆盖，不会多出重复行。
     * 校验失败抛 IllegalArgumentException，文案可直接展示给用户。
     */
    fun saveCount(
        context: Context,
        trayCode: String,
        materialCode: String,
        labelDate: String,
        quantity: Int,
    ): CountRow {
        val tray = trayCode.trim()
        val material = LabelParser.normalizeMaterial(materialCode.trim())
        if (tray.isEmpty()) throw IllegalArgumentException("请先填写或扫描托盘号")
        if (material.isEmpty()) throw IllegalArgumentException("请填写物料编码")
        if (!material.matches(Regex("^\\d{12}$")) && !material.matches(Regex("^\\d{9}01$"))) {
            throw IllegalArgumentException("物料编码应为 10 位、11 位末尾 01 或 12 位纯数字")
        }
        if (quantity <= 0) throw IllegalArgumentException("数量必须大于 0")
        val dateRaw = labelDate.trim()
        val date = when {
            dateRaw.isEmpty() -> DATE_UNKNOWN
            else -> {
                val normalized = LabelParser.normalizeDate(dateRaw)
                if (normalized.length != 8 || !normalized.all { it.isDigit() }) {
                    throw IllegalArgumentException("标签日期格式不对，请填 2026-09-15 或 20260915")
                }
                normalized
            }
        }
        val db = LocalDatabase.get(context).writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("tray_code", tray)
                put("material_code", material)
                put("label_date", date)
                put("quantity", quantity)
                put("created_at", now)
                put("dirty", 1)
            }
            db.insertWithOnConflict(
                "count_records", null, values, SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
            return CountRow(tray, material, date, quantity, now, true)
        } finally {
            db.endTransaction()
        }
    }

    /** 本地删除一笔清点并记墓碑（同步时删远程行）。 */
    fun deleteCount(context: Context, row: CountRow) {
        val db = LocalDatabase.get(context).writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "count_records",
                "tray_code = ? AND material_code = ? AND label_date = ?",
                arrayOf(row.trayCode, row.materialCode, row.labelDate),
            )
            val tombstone = ContentValues().apply {
                put("tray_code", row.trayCode)
                put("material_code", row.materialCode)
                put("label_date", row.labelDate)
                put("deleted_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict(
                "count_tombstones", null, tombstone, SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---------------- 同步 ----------------

    /**
     * 记数后推单条增量（刚记的那行）。成功返回 null；
     * 失败返回错误信息，脏标记保留，稍后全量同步再推。
     */
    fun pushDelta(context: Context, row: CountRow): String? {
        val url = SettingsActivity.getUrl(context)
        val token = SettingsActivity.getToken(context)
        if (url.isEmpty() || token.isEmpty()) return "未配置远程数据库"
        TursoCountClient.ensureTables(url, token)?.let { return it }
        TursoCountClient.upsertCount(
            url, token,
            TursoCountClient.CountRow(row.trayCode, row.materialCode, row.labelDate, row.quantity, row.createdAt),
        )?.let { return it }
        val db = LocalDatabase.get(context).writableDatabase
        val values = ContentValues().apply { put("dirty", 0) }
        db.update(
            "count_records", values,
            "tray_code = ? AND material_code = ? AND label_date = ?",
            arrayOf(row.trayCode, row.materialCode, row.labelDate),
        )
        return null
    }

    /** 删除后推墓碑（删远程行并清墓碑）。成功返回 null，失败返回错误信息。 */
    fun pushDelete(context: Context, row: CountRow): String? {
        val url = SettingsActivity.getUrl(context)
        val token = SettingsActivity.getToken(context)
        if (url.isEmpty() || token.isEmpty()) return "未配置远程数据库"
        TursoCountClient.ensureTables(url, token)?.let { return it }
        TursoCountClient.deleteCount(url, token, row.trayCode, row.materialCode, row.labelDate)
            ?.let { return it }
        val db = LocalDatabase.get(context).writableDatabase
        db.delete(
            "count_tombstones",
            "tray_code = ? AND material_code = ? AND label_date = ?",
            arrayOf(row.trayCode, row.materialCode, row.labelDate),
        )
        return null
    }

    /**
     * 全量同步：先推脏数据与墓碑删除，再拉远程。顺序不能反 —— 先拉会把未推的
     * 本地改动覆盖掉，也会把已删的行重新拉回来。
     * 成功返回 null，失败返回错误信息（本地数据不受影响，脏标记与墓碑保留）。
     */
    fun syncAll(context: Context): String? {
        val url = SettingsActivity.getUrl(context)
        val token = SettingsActivity.getToken(context)
        if (url.isEmpty() || token.isEmpty()) return "未配置远程数据库"
        TursoCountClient.ensureTables(url, token)?.let { return it }
        val db = LocalDatabase.get(context).writableDatabase
        // 推：脏清点行
        val dirtyRows = mutableListOf<TursoCountClient.CountRow>()
        db.rawQuery(
            "SELECT tray_code, material_code, label_date, quantity, created_at " +
                "FROM count_records WHERE dirty = 1",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                dirtyRows += TursoCountClient.CountRow(
                    c.getString(0), c.getString(1), c.getString(2),
                    c.getInt(3), c.getLong(4),
                )
            }
        }
        for (row in dirtyRows) {
            TursoCountClient.upsertCount(url, token, row)?.let { return it }
            val values = ContentValues().apply { put("dirty", 0) }
            db.update(
                "count_records", values,
                "tray_code = ? AND material_code = ? AND label_date = ?",
                arrayOf(row.trayCode, row.materialCode, row.labelDate),
            )
        }
        // 推：墓碑删除
        val tombstones = mutableListOf<Triple<String, String, String>>()
        db.rawQuery(
            "SELECT tray_code, material_code, label_date FROM count_tombstones",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                tombstones += Triple(c.getString(0), c.getString(1), c.getString(2))
            }
        }
        for ((tray, material, date) in tombstones) {
            TursoCountClient.deleteCount(url, token, tray, material, date)?.let { return it }
            db.delete(
                "count_tombstones",
                "tray_code = ? AND material_code = ? AND label_date = ?",
                arrayOf(tray, material, date),
            )
        }
        // 拉：远程清点行 —— 只写本地没有或不脏的行；脏行已在上面推过
        // （推成功才清脏），推失败会提前返回，所以走到这里的脏行不存在；
        // 墓碑里的行是已删的，跳过不拉，防复活。
        // 网页删过的行：本地未改过、远程已无 → 本地也删掉，否则网页删了、
        // App 里还留着，下次改数量还会推回来。只有拉取未截断（<1000 条）
        // 时才做，远程列表装不下时跳过，防误删。
        val (remoteRows, err) = TursoCountClient.listCounts(url, token)
        if (err != null) return err
        db.beginTransaction()
        try {
            if (remoteRows.size < 1000) {
                val remoteKeys = remoteRows.map {
                    Triple(it.trayCode, it.materialCode, it.labelDate)
                }.toSet()
                val localKeys = mutableListOf<Triple<String, String, String>>()
                db.rawQuery(
                    "SELECT tray_code, material_code, label_date FROM count_records WHERE dirty = 0",
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        localKeys += Triple(c.getString(0), c.getString(1), c.getString(2))
                    }
                }
                for ((tray, material, date) in localKeys) {
                    if (Triple(tray, material, date) !in remoteKeys) {
                        db.delete(
                            "count_records",
                            "tray_code = ? AND material_code = ? AND label_date = ?",
                            arrayOf(tray, material, date),
                        )
                    }
                }
            }
            for (row in remoteRows) {
                var dirty = false
                var exists = false
                var tombstoned = false
                db.rawQuery(
                    "SELECT dirty FROM count_records WHERE tray_code = ? AND material_code = ? AND label_date = ?",
                    arrayOf(row.trayCode, row.materialCode, row.labelDate),
                ).use { c ->
                    if (c.moveToFirst()) {
                        exists = true
                        dirty = c.getInt(0) != 0
                    }
                }
                if (exists && dirty) continue
                db.rawQuery(
                    "SELECT 1 FROM count_tombstones WHERE tray_code = ? AND material_code = ? AND label_date = ?",
                    arrayOf(row.trayCode, row.materialCode, row.labelDate),
                ).use { c ->
                    if (c.moveToFirst()) tombstoned = true
                }
                if (tombstoned) continue
                val values = ContentValues().apply {
                    put("tray_code", row.trayCode)
                    put("material_code", row.materialCode)
                    put("label_date", row.labelDate)
                    put("quantity", row.quantity)
                    put("created_at", row.createdAt)
                    put("dirty", 0)
                }
                db.insertWithOnConflict(
                    "count_records", null, values, SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return null
    }
}
