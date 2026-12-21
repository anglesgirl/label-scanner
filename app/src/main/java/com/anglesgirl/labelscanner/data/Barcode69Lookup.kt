package com.anglesgirl.labelscanner.data

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File

/** 69 码映射仓库。SQLite 是主数据源，旧 SP/JSON 只在首次启动时导入。 */
class Barcode69Lookup(context: Context) {

    /** 对照表一条：69 码对应的物料编码 + 型号（型号可空，旧数据没有）。 */
    data class Entry(val materialCode: String, val model: String = "")

    fun lookupEntry(ean69: String): Entry? {
        val ean = ean69.trim(); if (ean.isEmpty()) return null
        ensureImported()
        LocalDatabase.get(appContext).readableDatabase.rawQuery(
            "SELECT material_code, model FROM barcode69_lookup WHERE ean69 = ?", arrayOf(ean)
        ).use { c -> return if (c.moveToFirst()) Entry(c.getString(0) ?: "", c.getString(1) ?: "") else null }
    }

    fun lookupEntryByMaterial(materialCode: String): Pair<String, Entry>? {
        val m = materialCode.trim(); if (m.isEmpty()) return null
        ensureImported()
        LocalDatabase.get(appContext).readableDatabase.rawQuery(
            "SELECT ean69, model FROM barcode69_lookup WHERE material_code = ? LIMIT 1", arrayOf(m)
        ).use { c -> return if (c.moveToFirst()) (c.getString(0) ?: "") to Entry(m, c.getString(1) ?: "") else null }
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("barcode69_lookup", Context.MODE_PRIVATE)

    fun lookup(ean69: String): String? {
        val ean = ean69.trim()
        if (ean.isEmpty()) return null
        ensureImported()
        LocalDatabase.get(appContext).readableDatabase.query(
            "barcode69_lookup", arrayOf("material_code"), "ean69 = ?", arrayOf(ean), null, null, null
        ).use { cursor -> return if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    fun lookupRemote(ean69: String, onResult: (String?) -> Unit) {
        val ean = ean69.trim()
        if (ean.isEmpty()) { onResult(null); return }
        lookup(ean)?.let { onResult(it); return }
        val baseUrl = com.anglesgirl.labelscanner.SettingsActivity.getUrl(appContext)
        val token = com.anglesgirl.labelscanner.SettingsActivity.getToken(appContext)
        if (baseUrl.isEmpty() || token.isEmpty()) { onResult(null); return }
        Thread {
            try {
                val hit = Turso69Client.lookup(ean, baseUrl, token)
                if (hit != null) { learn(ean, hit.first); onResult(hit.first) } else onResult(null)
            } catch (_: Exception) { onResult(null) }
        }.start()
    }

    /**
     * 反向查：物料编码 → 69 码。
     *
     * 物料编码与 69 码是一一对应的，标签上两者可能只印出其中一个：
     *  - OCR 读到物料编码 → 用本方法补出 69 码
     *  - 条码扫到 69 码   → 用 lookup() 补出物料编码
     * 这样两路识别结果可以互补，任一路成功都能把另一路补齐。
     */
    fun lookupByMaterial(materialCode: String): String? {
        val m = materialCode.trim()
        if (m.isEmpty()) return null
        return try {
            // 走 material_code 索引单查，不再 readMap() 全表加载后遍历
            ensureImported()
            var found: String? = null
            LocalDatabase.get(appContext).readableDatabase.rawQuery(
                "SELECT ean69 FROM barcode69_lookup WHERE material_code = ? LIMIT 1", arrayOf(m)
            ).use { c -> if (c.moveToFirst()) found = c.getString(0) }
            found ?: lookupRemoteByMaterial(m)
        } catch (t: Throwable) {
            null
        }
    }

    /** 反向查的远程兜底（沿用与 lookupRemote 相同的服务）。 */
    private fun lookupRemoteByMaterial(materialCode: String): String? = try {
        null   // 本地表未命中：由调用方决定是否提示用户手工补，避免阻塞主线程
    } catch (t: Throwable) {
        null
    }


    /**
     * 读出本地全表（69 码 → 物料编码），供同步比对用。
     * 与 readMap() 的区别：这是给同步模块用的公开入口。
     */
    fun allLocal(): Map<String, String> {
        ensureImported()
        val out = LinkedHashMap<String, String>()
        try {
            val db = com.anglesgirl.labelscanner.data.LocalDatabase.get(appContext).readableDatabase
            // 用 rawQuery：SQLiteDatabase.query(table, columns) 这个重载并不存在
            // （只有带 selection/orderBy 等完整参数的那几个），之前调用方式编译不过。
            db.rawQuery("SELECT ean69, material_code FROM barcode69_lookup", null).use { c ->
                val iEan = c.getColumnIndex("ean69")
                val iMat = c.getColumnIndex("material_code")
                if (iEan < 0 || iMat < 0) return@use
                while (c.moveToNext()) {
                    val ean = c.getString(iEan)
                    val mat = c.getString(iMat)
                    if (!ean.isNullOrBlank() && !mat.isNullOrBlank()) out[ean.trim()] = mat.trim()
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("Barcode69Lookup", "读本地全表失败", t)
        }
        return out
    }

    /** 批量写入（同步拉取用）：只写本地没有的，不覆盖已有，避免误改用户数据。 */
    fun putIfAbsent(items: Map<String, String>): Int {
        var n = 0
        for ((ean, mat) in items) {
            if (lookup(ean) == null) { learn(ean, mat); n++ }
        }
        return n
    }

    /** 读出本地全表带型号（69 码 → 物料+型号），供同步比对用。 */
    fun allLocalEntries(): Map<String, Entry> {
        ensureImported()
        val out = LinkedHashMap<String, Entry>()
        try {
            LocalDatabase.get(appContext).readableDatabase.rawQuery(
                "SELECT ean69, material_code, model FROM barcode69_lookup", null
            ).use { c ->
                while (c.moveToNext()) {
                    val ean = c.getString(0)?.trim().orEmpty()
                    val mat = c.getString(1)?.trim().orEmpty()
                    if (ean.isNotEmpty() && mat.isNotEmpty()) {
                        out[ean] = Entry(mat, c.getString(2)?.trim().orEmpty())
                    }
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("Barcode69Lookup", "读本地全表(带型号)失败", t)
        }
        return out
    }

    /** 批量写入带型号（同步拉取用）：只补本地没有的；已有但型号为空的补型号。 */
    fun putIfAbsentEntries(items: Map<String, Entry>): Int {
        var n = 0
        for ((ean, entry) in items) {
            val cur = lookupEntry(ean)
            when {
                cur == null -> { learn(ean, entry.materialCode, entry.model); n++ }
                cur.model.isBlank() && entry.model.isNotBlank() &&
                    cur.materialCode == entry.materialCode -> learn(ean, cur.materialCode, entry.model)
            }
        }
        return n
    }

    fun learn(ean69: String, materialCode: String, model: String = "") {
        val ean = ean69.trim(); val material = materialCode.trim()
        if (ean.isEmpty() || material.isEmpty()) return
        // 防污染：69 视图下直接保存会 learn(69,69) 覆盖正确映射；物料本身是
        // 13 位 69 码也不是真物料，一律不学（记录保存入口另有拦截+反查）。
        if (ean == material || Regex("^69\\d{11}$").matches(material)) return
        ensureImported()
        // 型号没识别到时保留对照表里已有的，不被空值冲掉
        val keepModel = model.trim().ifEmpty { lookupEntry(ean)?.model ?: "" }
        val values = ContentValues().apply {
            put("ean69", ean); put("material_code", material); put("model", keepModel)
            put("updated_at", System.currentTimeMillis())
        }
        LocalDatabase.get(appContext).writableDatabase.insertWithOnConflict(
            "barcode69_lookup", null, values, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
        )
        scheduleExternalBackup()
    }

    /**
     * 外部 JSON 只是人工恢复备份，不再每次 learn 全量重写：
     * 原实现 readMap() 全表读 + MediaStore 删/建文件，保存路径逐条 learn 时
     * 是 O(n²)，数据多了点保存要等 2 秒。改为合并延迟备份（5 秒内多次只写一次，
     * 后台线程执行，不阻塞保存）。
     */
    private fun scheduleExternalBackup() {
        synchronized(backupLock) {
            if (backupScheduled) return
            backupScheduled = true
        }
        backupExecutor.execute {
            try { Thread.sleep(5_000) } catch (_: InterruptedException) { }
            synchronized(backupLock) { backupScheduled = false }
            try { writeExternal(readMap()) } catch (_: Exception) { }
        }
    }

    /** 删除一条映射（本地）。云端删除由调用方先做成功再调这里，双删防同步复活。 */
    fun delete(ean69: String): Boolean {
        val ean = ean69.trim(); if (ean.isEmpty()) return false
        ensureImported()
        val n = LocalDatabase.get(appContext).writableDatabase
            .delete("barcode69_lookup", "ean69 = ?", arrayOf(ean))
        if (n > 0) scheduleExternalBackup()   // 备份里也去掉，防换机导入复活
        return n > 0
    }

    fun size(): Int {
        ensureImported()
        LocalDatabase.get(appContext).readableDatabase.rawQuery("SELECT COUNT(*) FROM barcode69_lookup", null).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    private fun ensureImported() {
        val marker = appContext.getSharedPreferences("local_database_migration", Context.MODE_PRIVATE)
        if (marker.getBoolean("lookup_imported", false)) return
        val db = LocalDatabase.get(appContext).writableDatabase
        db.beginTransaction()
        try {
            val old = readLegacyMap()
            val cursor = db.rawQuery("SELECT COUNT(*) FROM barcode69_lookup", null)
            val empty = cursor.use { it.moveToFirst() && it.getInt(0) == 0 }
            if (empty) {
                val now = System.currentTimeMillis()
                val values = ContentValues()
                old.keys().forEach { ean ->
                    // 备份格式两种：旧版纯字符串物料；新版 {"material":..,"model":..}
                    val obj = old.optJSONObject(ean)
                    val material = (obj?.optString("material") ?: old.optString(ean)).trim()
                    val model = obj?.optString("model")?.trim().orEmpty()
                    if (material.isNotEmpty()) {
                        values.clear(); values.put("ean69", ean); values.put("material_code", material)
                        values.put("model", model); values.put("updated_at", now)
                        db.insertWithOnConflict("barcode69_lookup", null, values, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        marker.edit().putBoolean("lookup_imported", true).apply()
    }

    private fun readMap(): JSONObject {
        val out = JSONObject()
        LocalDatabase.get(appContext).readableDatabase.rawQuery("SELECT ean69, material_code, model FROM barcode69_lookup", null).use { c ->
            while (c.moveToNext()) {
                val model = c.getString(2)?.trim().orEmpty()
                // 有型号写对象带上型号，换机恢复不丢；无型号保持旧纯字符串格式
                if (model.isEmpty()) out.put(c.getString(0), c.getString(1))
                else out.put(c.getString(0), JSONObject().put("material", c.getString(1)).put("model", model))
            }
        }
        return out
    }

    private fun readLegacyMap(): JSONObject {
        val raw = prefs.getString("map", null)
        if (raw != null) return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                appContext.contentResolver.query(collection, arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(EXT_FILE), null)?.use { c ->
                    if (c.moveToFirst()) {
                        val uri = Uri.withAppendedPath(collection, c.getLong(0).toString())
                        appContext.contentResolver.openInputStream(uri)?.bufferedReader()?.use { JSONObject(it.readText()) } ?: JSONObject()
                    } else JSONObject()
                } ?: JSONObject()
            } else {
                val file = File(appContext.getExternalFilesDir(null), EXT_FILE)
                if (file.exists()) JSONObject(file.readText()) else JSONObject()
            }
        } catch (_: Exception) { JSONObject() }
    }

    private fun writeExternal(map: JSONObject) {
        try {
            if (Build.VERSION.SDK_INT < 29) {
                File(appContext.getExternalFilesDir(null), EXT_FILE).writeText(map.toString()); return
            }
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            appContext.contentResolver.delete(collection, "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(EXT_FILE))
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, EXT_FILE); put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, EXT_DIR); put(MediaStore.Downloads.IS_PENDING, 1)
            }
            appContext.contentResolver.insert(collection, values)?.let { uri ->
                appContext.contentResolver.openOutputStream(uri)?.use { it.write(map.toString().toByteArray()) }
                values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0); appContext.contentResolver.update(uri, values, null, null)
            }
        } catch (_: Exception) { /* SQLite remains the source of truth. */ }
    }

    private companion object {
        const val EXT_FILE = "barcode69_lookup.json"
        const val EXT_DIR = "Download/LabelScanner"
        private val backupLock = Any()
        private var backupScheduled = false
        private val backupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "lookup69-backup").apply { isDaemon = true }
        }
    }
}