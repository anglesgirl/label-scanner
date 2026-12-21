package com.anglesgirl.labelscanner.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Turso libsql HTTP API 客户端（69 码反查库）。
 * 内部使用：连接地址 + token 由用户在设置页手动配置，App 不内置。
 * API: POST {base}/v2/pipeline，Authorization: Bearer <token>
 */
object Turso69Client {

    /** 查询：最终 ean → materialCode/materialName，未命中返回 null，异常返回 error 前缀 */
    fun lookup(ean: String, baseUrl: String, token: String): Pair<String, String?>? {
        val sql = "SELECT material_code, material_name FROM ean69_lookup WHERE ean = ?"
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject()
                .put("sql", sql)
                .put("args", JSONArray().put(
                    JSONObject().put("type", "text").put("value", ean)))
            )
        ))
        val resp = post(baseUrl, token, body)
            ?: return null
        val results = resp.optJSONArray("results")
        val first = results?.optJSONObject(0) ?: return null
        if (first.optString("type") != "ok") return null
        val rows = first.optJSONObject("response")?.optJSONObject("result")?.optJSONArray("rows")
            ?: return null
        if (rows.length() == 0) return null
        val row = rows.optJSONArray(0) ?: return null
        val code = row.optJSONObject(0)?.optString("value", "") ?: ""
        val name = row.optJSONObject(1)?.optString("value", "") ?: ""
        return if (code.isNotEmpty()) code to (name.ifEmpty { null }) else null
    }

    /** 云端一行：69 码 + 物料 + 物料名称 + 型号（型号列后加，旧库可能没有）。 */
    data class Row(val ean: String, val materialCode: String, val name: String, val model: String = "")

    private var modelColumnReady = false

    /** 给云端表补型号列（幂等尝试，失败不阻断：后续查询自动回落旧列）。 */
    fun ensureModelColumn(baseUrl: String, token: String) {
        if (modelColumnReady) return
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject()
                .put("sql", "ALTER TABLE ean69_lookup ADD COLUMN model TEXT DEFAULT ''"))
        ))
        // 已有该列时报错属正常；无论成败都标记已尝试，避免每次同步重复发
        post(baseUrl, token, body)
        modelColumnReady = true
    }

    /** 写入/更新一条（管理端用）：成功返回 null，失败返回错误信息 */
    fun upsert(baseUrl: String, token: String, ean: String, materialCode: String, name: String?): String? =
        upsert(baseUrl, token, ean, materialCode, name, "")

    /** 带型号写入；云端无 model 列时回落旧四列写法，型号暂不同步但物料照常。 */
    fun upsert(baseUrl: String, token: String, ean: String, materialCode: String, name: String?, model: String): String? {
        ensureModelColumn(baseUrl, token)
        val withModel = execUpsert(baseUrl, token,
            "INSERT OR REPLACE INTO ean69_lookup (ean, material_code, material_name, model, created_at) VALUES (?, ?, ?, ?, ?)",
            listOf(ean, materialCode, name ?: "", model, "2026-08-11"))
        if (withModel == null) return null
        return execUpsert(baseUrl, token,
            "INSERT OR REPLACE INTO ean69_lookup (ean, material_code, material_name, created_at) VALUES (?, ?, ?, ?)",
            listOf(ean, materialCode, name ?: "", "2026-08-11"))
    }

    private fun execUpsert(baseUrl: String, token: String, sql: String, args: List<String>): String? {
        val arr = JSONArray(); args.forEach { arr.put(txt(it)) }
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject().put("sql", sql).put("args", arr))
        ))
        val resp = post(baseUrl, token, body) ?: return "请求失败"
        val first = resp.optJSONArray("results")?.optJSONObject(0)
            ?: return "响应异常: ${resp.optString("error")}"
        return if (first.optString("type") == "ok") null
        else first.optJSONObject("error")?.optString("message") ?: "未知错误"
    }

    /** 连接测试：SELECT 1 */
    fun testConnection(baseUrl: String, token: String): String? {
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject().put("sql", "SELECT 1"))
        ))
        val resp = post(baseUrl, token, body) ?: return "网络/响应失败"
        val first = resp.optJSONArray("results")?.optJSONObject(0)
            ?: return "响应异常: ${resp.optString("error")}"
        return if (first.optString("type") == "ok") null
        else first.optJSONObject("error")?.optString("message") ?: "未知错误"
    }

    /**
     * 查询全部映射带型号。返回 (行, 错误)：**拉取失败必须带错误返回，绝不能
     * 抹成空表**——同步层会把空远程当真空表，把本地全量推上去覆盖云端冲突行。
     * 仅当四列查询明确报无 model 列（旧库）时才回落三列查询。
     */
    fun listAllEntries(baseUrl: String, token: String): Pair<List<Row>, String?> {
        ensureModelColumn(baseUrl, token)
        val (rows, err) = queryRows(baseUrl, token,
            "SELECT ean, material_code, material_name, model FROM ean69_lookup ORDER BY ean")
        if (err == null) return rows to null
        if (!err.contains("no such column", ignoreCase = true)) return emptyList<Row>() to err
        return queryRows(baseUrl, token,
            "SELECT ean, material_code, material_name FROM ean69_lookup ORDER BY ean")
    }

    private fun queryRows(baseUrl: String, token: String, sql: String): Pair<List<Row>, String?> {
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject().put("sql", sql))
        ))
        val resp = post(baseUrl, token, body) ?: return emptyList<Row>() to "请求失败"
        val first = resp.optJSONArray("results")?.optJSONObject(0)
            ?: return emptyList<Row>() to "响应异常: ${resp.optString("error")}"
        if (first.optString("type") != "ok") {
            return emptyList<Row>() to (first.optJSONObject("error")?.optString("message") ?: "未知错误")
        }
        val rows = first.optJSONObject("response")?.optJSONObject("result")?.optJSONArray("rows")
            ?: return emptyList<Row>() to "响应异常：无 rows"
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONArray(i) ?: continue
                val ean = row.optJSONObject(0)?.optString("value", "") ?: ""
                val code = row.optJSONObject(1)?.optString("value", "") ?: ""
                val name = row.optJSONObject(2)?.optString("value", "") ?: ""
                val model = row.optJSONObject(3)?.optString("value", "") ?: ""
                if (ean.isNotEmpty() && code.isNotEmpty()) {
                    add(Row(ean, code, name, model))
                }
            }
        } to null
    }

    /** 删除一条映射：成功返回 null，失败返回错误信息 */
    fun delete(baseUrl: String, token: String, ean: String): String? {
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject()
                .put("sql", "DELETE FROM ean69_lookup WHERE ean = ?")
                .put("args", JSONArray().put(txt(ean))))
        ))
        val resp = post(baseUrl, token, body) ?: return "请求失败"
        val first = resp.optJSONArray("results")?.optJSONObject(0)
            ?: return "响应异常: ${resp.optString("error")}"
        return if (first.optString("type") == "ok") null
        else first.optJSONObject("error")?.optString("message") ?: "未知错误"
    }

    private fun txt(v: String) = JSONObject().put("type", "text").put("value", v)

    private fun post(baseUrl: String, token: String, body: JSONObject): JSONObject? {
        return try {
            // 兼容 libsql:// 前缀（Turso 客户端协议名）：HTTP API 必须用 https://
            val httpUrl = baseUrl.trim().replaceFirst("libsql://", "https://")
            val u = URL(if (httpUrl.endsWith("/v2/pipeline")) httpUrl else "$httpUrl/v2/pipeline")
            val conn = u.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                JSONObject().put("error", "HTTP $code")
            } else {
                conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            }
        } catch (e: Exception) {
            null
        }
    }
}