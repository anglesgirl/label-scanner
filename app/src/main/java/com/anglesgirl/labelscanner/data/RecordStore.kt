package com.anglesgirl.labelscanner.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.anglesgirl.labelscanner.model.LabelResult
import com.anglesgirl.labelscanner.model.SlipOcrParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 本地记录仓库。SQLite 是主数据源，旧 JSON 仅用于首次迁移和人工恢复。 */
object RecordStore {
    private const val FILE_NAME = "label_records.json"
    private const val EXT_DIR = "Download/LabelScanner"
    private const val PREFS = "local_database_migration"
    private const val IMPORTED = "records_imported"
    private const val LAST_SAVED_SERIAL_KEY = "last_saved_serial_number"

    fun load(context: Context): MutableList<LabelResult> {
        ensureImported(context)
        val db = LocalDatabase.get(context).readableDatabase
        db.rawQuery("SELECT * FROM records ORDER BY id", null).use { cursor ->
            val list = mutableListOf<LabelResult>()
            while (cursor.moveToNext()) list += fromCursor(cursor)
            return list
        }
    }

    /** 按托盘查：走 tray_code 索引，只读该托盘的行（不再全表加载后 filter）。 */
    fun loadByTrayCode(context: Context, trayCode: String): MutableList<LabelResult> {
        ensureImported(context)
        val db = LocalDatabase.get(context).readableDatabase
        db.rawQuery("SELECT * FROM records WHERE tray_code = ? ORDER BY id", arrayOf(trayCode)).use { cursor ->
            val list = mutableListOf<LabelResult>()
            while (cursor.moveToNext()) list += fromCursor(cursor)
            return list
        }
    }

    /** 单托盘条数：SQL COUNT 走索引，比 loadByTrayCode(...).size 快一个量级。 */
    fun countByTrayCode(context: Context, trayCode: String): Int {
        ensureImported(context)
        LocalDatabase.get(context).readableDatabase
            .rawQuery("SELECT COUNT(*) FROM records WHERE tray_code = ?", arrayOf(trayCode)).use { c ->
                return if (c.moveToFirst()) c.getInt(0) else 0
            }
    }

    /**
     * 某单据下某物料的已采集数量：采集记录按单号归集，数量按标签 PCS 累加。
     * 物料码归一化后比对（10 位补 01 成 12 位），主码/副码任一对上就算——
     * 同一物料在标签与单据上可能写不同形式。
     * 同一个 SN 重扫只算一次（数量不能因重扫再涨）；没 SN 的辅助记录逐条算。
     * 没采到返回 0；单号或物料为空也返回 0。
     */
    fun collectedQtyByMaterial(context: Context, slipNo: String, materialCode: String): Int {
        val no = slipNo.trim()
        val mat = SlipOcrParser.normalizeMaterial(materialCode)
        if (no.isEmpty() || mat.isEmpty()) return 0
        ensureImported(context)
        val db = LocalDatabase.get(context).readableDatabase
        db.rawQuery(
            "SELECT serial_number, material_code, second_material_code, quantity FROM records WHERE slip_no = ?",
            arrayOf(no),
        ).use { c ->
            var total = 0
            val seenSn = mutableSetOf<String>()
            while (c.moveToNext()) {
                val sn = (c.getString(0) ?: "").trim()
                if (sn.isNotEmpty() && !seenSn.add(sn)) continue
                val m1 = SlipOcrParser.normalizeMaterial(c.getString(1) ?: "")
                val m2 = SlipOcrParser.normalizeMaterial(c.getString(2) ?: "")
                if (m1 == mat || m2 == mat) total += c.getInt(3)
            }
            return total
        }
    }

    /**
     * 当前托盘的有效序列号数；排除没有序列号的辅助记录。
     * 重复的 SN 只算一次（COUNT DISTINCT）—— 同一个 SN 重扫/重复保存，
     * 数量不能再涨（用户 2026-11-15：“不管箱号，还是 SN 号，重复的都不能算增加”）。
     */
    fun countSerialNumbersByTrayCode(context: Context, trayCode: String): Int {
        ensureImported(context)
        LocalDatabase.get(context).readableDatabase
            .rawQuery(
                "SELECT COUNT(DISTINCT TRIM(serial_number)) FROM records WHERE tray_code = ? AND TRIM(serial_number) <> ''",
                arrayOf(trayCode),
            ).use { c ->
                return if (c.moveToFirst()) c.getInt(0) else 0
            }
    }

    /**
     * 当前托盘的箱数：去重后的箱号个数。
     * 注意：保存是「每 SN 一行」，一箱多个 SN 会产生多行，所以不能拿记录条数当箱数——
     * 记录条数等于 SN 数（用户 2026-11-15 实测：托盘 TP36277469 箱数与 SN 数同为 144）。
     * 箱号为空的记录不计入（没箱号不算一箱）。
     */
    fun countDistinctBoxesByTrayCode(context: Context, trayCode: String): Int {
        ensureImported(context)
        LocalDatabase.get(context).readableDatabase
            .rawQuery(
                "SELECT COUNT(DISTINCT box_code) FROM records WHERE tray_code = ? AND TRIM(box_code) <> ''",
                arrayOf(trayCode),
            ).use { c ->
                return if (c.moveToFirst()) c.getInt(0) else 0
            }
    }

    /** 托盘列表：SQL DISTINCT，不再全表加载后 distinct。 */
    fun getAllTrayCodes(context: Context): List<String> {
        ensureImported(context)
        LocalDatabase.get(context).readableDatabase
            .rawQuery(
                "SELECT DISTINCT tray_code FROM records WHERE tray_code <> '' ORDER BY tray_code", null
            ).use { c ->
                val list = mutableListOf<String>()
                while (c.moveToNext()) list += c.getString(0)
                return list
            }
    }

    /** 全量替换在一个事务内完成，兼容现有编辑页按下标保存的接口。 */
    fun save(context: Context, records: List<LabelResult>) {
        ensureImported(context)
        val database = LocalDatabase.get(context).writableDatabase
        // 重码防护（2026-09-15 用户反馈"保存时有重码会崩溃"）：
        // serial_number 有 UNIQUE 索引，全量 insertOrThrow 遇重复 SN 会抛
        // SQLiteConstraintException。同 SN 只保留一条（按 trim 后比较）。
        val deduped = records.distinctBy { it.serialNumber.trim() }
        database.beginTransaction()
        try {
            database.delete("records", null, null)
            deduped.forEach { insert(database, it) }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        // 外部 JSON 备份合并延迟写，不再同步全量序列化 + MediaStore 删/建（数据多时秒级卡顿）
        scheduleExternalBackup(context)
    }

    private val backupLock = Any()
    private var backupScheduled = false
    private val backupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "records-backup").apply { isDaemon = true }
    }

    /** 合并延迟外部备份：5 秒内多次保存只写一次，后台执行。 */
    private fun scheduleExternalBackup(context: Context) {
        val appContext = context.applicationContext
        synchronized(backupLock) {
            if (backupScheduled) return
            backupScheduled = true
        }
        backupExecutor.execute {
            try { Thread.sleep(5_000) } catch (_: InterruptedException) { }
            synchronized(backupLock) { backupScheduled = false }
            try { writeExternal(appContext, load(appContext)) } catch (_: Exception) { }
        }
    }

    /** 增量更新一条（编辑页）：按旧 SN 定位，只改一行，不再全量 load+save。返回受影响行数。 */
    fun updateBySerial(context: Context, oldSerial: String, record: LabelResult): Int {
        ensureImported(context)
        val db = LocalDatabase.get(context).writableDatabase
        val n = db.update("records", values(record), "serial_number = ?", arrayOf(oldSerial.trim()))
        if (n > 0) scheduleExternalBackup(context)
        return n
    }

    /** 增量删一条（列表长按）：按 SN+托盘定位。 */
    fun deleteBySerial(context: Context, serial: String, trayCode: String): Int {
        ensureImported(context)
        val db = LocalDatabase.get(context).writableDatabase
        val n = db.delete(
            "records", "serial_number = ? AND tray_code = ?",
            arrayOf(serial.trim(), trayCode),
        )
        if (n > 0) scheduleExternalBackup(context)
        return n
    }

    /** 增量删整托盘（或未分配记录）：单条 DELETE 走 tray_code 索引。 */
    fun deleteByTray(context: Context, trayCode: String, unassigned: Boolean): Int {
        ensureImported(context)
        val db = LocalDatabase.get(context).writableDatabase
        val n = if (unassigned) {
            db.delete("records", "TRIM(tray_code) = ''", null)
        } else {
            db.delete("records", "tray_code = ?", arrayOf(trayCode))
        }
        if (n > 0) scheduleExternalBackup(context)
        return n
    }

    /** 增量改托盘号：单条 UPDATE，不再全量 load+save。返回受影响行数。 */
    fun renameTray(context: Context, oldTray: String, newTray: String, unassigned: Boolean): Int {
        ensureImported(context)
        val db = LocalDatabase.get(context).writableDatabase
        val values = ContentValues().apply { put("tray_code", newTray) }
        val n = if (unassigned) {
            db.update("records", values, "TRIM(tray_code) = ''", null)
        } else {
            db.update("records", values, "tray_code = ?", arrayOf(oldTray))
        }
        if (n > 0) scheduleExternalBackup(context)
        return n
    }

    /**
     * 追加/更新（按 SN upsert）。扫描入库的主路径：
     * 事务内只碰新记录对应行，不再全量替换；也不再每次全量重写外部 JSON——
     * 那是数据量大后的卡顿源（O(n) × 每次），SQLite 已是主数据源，
     * 备份职责交给导出（xlsx）与首次迁移逻辑。
     */
    fun append(context: Context, newRecords: List<LabelResult>) {
        ensureImported(context)
        // 采集跟单：没带单号的新记录，自动带上当前单据（拍单后采集即跟单）；
        // 已有单号的不动（重扫同一 SN 时保留第一次的单号）。
        val currentSlip = SlipStore.getCurrent(context)
        if (currentSlip.isNotBlank()) {
            newRecords.forEach { if (it.slipNo.isBlank()) it.slipNo = currentSlip }
        }
        val database = LocalDatabase.get(context).writableDatabase
        database.beginTransaction()
        try {
            var lastSavedSerial: String? = null
            // 批内重码防护：同 SN（trim 后）只保留第一条，避免 update 兜不住
            // （如 "SN123 " 与 "SN123" 判为不同码 → insertOrThrow 冲突崩溃）
            newRecords.distinctBy { it.serialNumber.trim() }.forEach { record ->
                val values = values(record)
                // 重扫没识别到的可选字段是空串，不等于删除意图：从 UPDATE 里摘掉，
                // 保留已存值（69/型号/箱号/日期/单号等），防整行覆盖冲空。
                // insert 路径列有 DEFAULT ''，摘掉不影响新行。
                if (record.ean69.isBlank()) {
                    values.remove("ean69"); values.remove("material_from_ean69")
                }
                if (record.model.isBlank()) values.remove("model")
                if (record.secondMaterialCode.isBlank()) values.remove("second_material_code")
                if (record.boxCode.isBlank()) values.remove("box_code")
                if (record.productionDate.isBlank()) values.remove("production_date")
                if (record.color.isBlank()) values.remove("color")
                if (record.tonerModel.isBlank()) values.remove("toner_model")
                if (record.slipNo.isBlank()) values.remove("slip_no")
                val serial = record.serialNumber.trim()
                if (serial.isBlank()) return@forEach
                val updated = database.update(
                    "records", values, "serial_number = ?", arrayOf(serial)
                )
                if (updated == 0) database.insertOrThrow("records", null, values)
                // 只记本次成功执行过 upsert 的 SN；空值跳过，批内重复仍为 first wins。
                lastSavedSerial = serial
            }
            lastSavedSerial?.let { serial ->
                database.execSQL(
                    "INSERT OR REPLACE INTO app_metadata (key, value) VALUES (?, ?)",
                    arrayOf(LAST_SAVED_SERIAL_KEY, serial),
                )
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** 最近一次成功 append 实际保存的 SN；旧库回退只查询 id 最大的一条有效记录。 */
    fun getLastSavedSerialNumber(context: Context): String? {
        ensureImported(context)
        val db = LocalDatabase.get(context).readableDatabase
        db.rawQuery(
            "SELECT value FROM app_metadata WHERE key = ? LIMIT 1",
            arrayOf(LAST_SAVED_SERIAL_KEY),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        db.rawQuery(
            "SELECT serial_number FROM records WHERE TRIM(serial_number) <> '' ORDER BY id DESC LIMIT 1",
            null,
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
        }
    }

    private fun ensureImported(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(IMPORTED, false)) return
        val database = LocalDatabase.get(context).writableDatabase
        database.beginTransaction()
        try {
            if (database.query("records", arrayOf("id"), null, null, null, null, null, "1").count == 0) {
                (readInternal(context).ifEmpty { readExternal(context) }).forEach { insert(database, it) }
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        prefs.edit().putBoolean(IMPORTED, true).apply()
    }

    private fun insert(db: android.database.sqlite.SQLiteDatabase, record: LabelResult) {
        db.insertOrThrow("records", null, values(record))
    }

    private fun values(r: LabelResult) = ContentValues().apply {
        put("barcodes", r.barcodes.joinToString("\n")); put("ocr_text", r.ocrText)
        put("supplier", r.supplier); put("serial_number", r.serialNumber.trim())
        put("material_code", r.materialCode); put("quantity", r.quantity)
        put("second_material_code", r.secondMaterialCode)
        put("production_date", r.productionDate); put("ean69", r.ean69)
        put("material_from_ean69", if (r.materialFromEan69) 1 else 0)
        put("model", r.model); put("color", r.color); put("toner_model", r.tonerModel)
        put("tray_code", r.trayCode); put("box_code", r.boxCode)
        put("slip_no", r.slipNo)
    }

    private fun fromCursor(c: android.database.Cursor) = LabelResult(
        barcodes = c.string("barcodes").split("\n").filter { it.isNotBlank() },
        ocrText = c.string("ocr_text"), supplier = c.string("supplier"),
        serialNumber = c.string("serial_number"), materialCode = c.string("material_code"),
        secondMaterialCode = try { c.string("second_material_code") } catch (_: Exception) { "" },
        quantity = c.getInt(c.getColumnIndexOrThrow("quantity")),
        productionDate = c.string("production_date"), ean69 = c.string("ean69"),
        materialFromEan69 = c.getInt(c.getColumnIndexOrThrow("material_from_ean69")) != 0,
        model = c.string("model"), color = c.string("color"), tonerModel = c.string("toner_model"),
        trayCode = c.string("tray_code"), boxCode = c.string("box_code"),
        slipNo = try { c.string("slip_no") } catch (_: Exception) { "" }
    )

    private fun android.database.Cursor.string(name: String): String =
        getString(getColumnIndexOrThrow(name)) ?: ""

    // ---------- Legacy JSON import / public recovery backup ----------
    private fun internalFile(context: Context) = File(context.filesDir, FILE_NAME)
    private fun readInternal(context: Context) = readJsonFile(internalFile(context))

    private fun readExternal(context: Context): MutableList<LabelResult> = if (Build.VERSION.SDK_INT >= 29) {
        try {
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            context.contentResolver.query(collection, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(FILE_NAME), null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val uri = Uri.withAppendedPath(collection, cursor.getLong(0).toString())
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { parseJson(it.readText()) }
                        ?: mutableListOf()
                } else mutableListOf()
            } ?: mutableListOf()
        } catch (_: Exception) { mutableListOf() }
    } else readJsonFile(File(context.getExternalFilesDir(null), FILE_NAME))

    private fun readJsonFile(file: File): MutableList<LabelResult> = try {
        if (file.exists()) parseJson(file.readText()) else mutableListOf()
    } catch (_: Exception) { mutableListOf() }

    private fun writeExternal(context: Context, records: List<LabelResult>) {
        try {
            val json = toJson(records)
            if (Build.VERSION.SDK_INT < 29) {
                File(context.getExternalFilesDir(null), FILE_NAME).writeText(json)
                return
            }
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            context.contentResolver.delete(collection, "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(FILE_NAME))
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME); put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, EXT_DIR); put(MediaStore.Downloads.IS_PENDING, 1)
            }
            context.contentResolver.insert(collection, values)?.let { uri ->
                context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
                values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
        } catch (_: Exception) { /* SQLite remains the source of truth. */ }
    }

    private fun toJson(records: List<LabelResult>): String = JSONArray().apply {
        records.forEach { r -> put(JSONObject().apply {
            put("barcodes", r.barcodes.joinToString("\n")); put("ocrText", r.ocrText); put("supplier", r.supplier)
            put("serialNumber", r.serialNumber); put("materialCode", r.materialCode); put("quantity", r.quantity)
            put("productionDate", r.productionDate); put("ean69", r.ean69); put("materialFromEan69", r.materialFromEan69)
            put("model", r.model); put("color", r.color); put("tonerModel", r.tonerModel); put("trayCode", r.trayCode); put("boxCode", r.boxCode)
            put("slipNo", r.slipNo)
        }) }
    }.toString()

    private fun parseJson(raw: String): MutableList<LabelResult> = JSONArray(raw).let { arr ->
        MutableList(arr.length()) { i -> arr.getJSONObject(i).let { o -> LabelResult(
            barcodes = o.optString("barcodes").split("\n").filter { it.isNotBlank() }, ocrText = o.optString("ocrText"),
            supplier = o.optString("supplier", "NA"), serialNumber = o.optString("serialNumber"), materialCode = o.optString("materialCode"),
            quantity = o.optInt("quantity", 1), productionDate = o.optString("productionDate"), ean69 = o.optString("ean69"),
            materialFromEan69 = o.optBoolean("materialFromEan69"), model = o.optString("model"), color = o.optString("color"),
            tonerModel = o.optString("tonerModel"), trayCode = o.optString("trayCode"), boxCode = o.optString("boxCode"),
            slipNo = o.optString("slipNo")
        ) } }.toMutableList()
    }

    /** 整托补/改单号：该托盘全部记录改成指定单号（托盘中心长按、导出时绑定都走这里）。 */
    fun updateTraySlipNo(context: Context, trayCode: String, slipNo: String) {
        ensureImported(context)
        val db = LocalDatabase.get(context).writableDatabase
        val values = ContentValues().apply { put("slip_no", slipNo) }
        db.update("records", values, "tray_code = ?", arrayOf(trayCode))
    }
}
