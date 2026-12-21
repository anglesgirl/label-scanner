package com.anglesgirl.labelscanner.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Turso libsql HTTP API 客户端（清点：count_records）。
 * 写法沿用 TursoLedgerClient：HttpURLConnection + org.json，零新依赖。
 * 所有函数都是同步阻塞调用，只能在后台线程调用（调用方走 DbExecutor）。
 * 连接地址 + token 一律复用 SettingsActivity.getUrl()/getToken()，本文件不保存任何凭据；
 * 返回的错误信息只含服务端消息，不含地址或 token。
 *
 * 清点与台账互不干扰：清点只写 count_records，不动 ledger_stock 结存、
 * 不产生 ledger_movements 流水。行粒度是（托盘号，物料编码，标签日期）→ 数量，
 * 三者合起来是主键；数量永远是人工清点数，不从任何识别结果取。
 */
object TursoCountClient {

    data class CountRow(
        val trayCode: String,
        val materialCode: String,
        val labelDate: String,
        val quantity: Int,
        val createdAt: Long,
    )

    /** 首次使用清点时建表（已存在则不动）。成功返回 null，失败返回错误信息。 */
    fun ensureTables(baseUrl: String, token: String): String? {
        val sql = "CREATE TABLE IF NOT EXISTS count_records (" +
            "tray_code TEXT NOT NULL, " +
            "material_code TEXT NOT NULL, " +
            "label_date TEXT NOT NULL, " +
            "quantity INTEGER NOT NULL, " +
            "created_at INTEGER NOT NULL DEFAULT 0, " +
            "PRIMARY KEY (tray_code, material_code, label_date))"
        return execute(baseUrl, token, sql, emptyList())
    }

    /**
     * 清点行 upsert（按托盘+物料+日期主键覆盖）。成功返回 null，失败返回错误信息。
     * 用 ON CONFLICT DO UPDATE 而不用 INSERT OR REPLACE：REPLACE 会整行删掉重建，
     * 把网页录入的型号（model 列，App 本地没有）清掉；DO UPDATE 只改数量与时间，
     * 其他列原样保留。
     */
    fun upsertCount(baseUrl: String, token: String, row: CountRow): String? {
        val sql = "INSERT INTO count_records " +
            "(tray_code, material_code, label_date, quantity, created_at) VALUES (?, ?, ?, ?, ?) " +
            "ON CONFLICT(tray_code, material_code, label_date) DO UPDATE SET " +
            "quantity = excluded.quantity, created_at = excluded.created_at"
        return execute(
            baseUrl, token, sql,
            listOf(
                txt(row.trayCode), txt(row.materialCode), txt(row.labelDate),
                num(row.quantity.toLong()), num(row.createdAt),
            ),
        )
    }

    /** 删除一笔清点行（按三元主键）。成功返回 null，失败返回错误信息。 */
    fun deleteCount(baseUrl: String, token: String, trayCode: String, materialCode: String, labelDate: String): String? {
        val sql = "DELETE FROM count_records WHERE tray_code = ? AND material_code = ? AND label_date = ?"
        return execute(baseUrl, token, sql, listOf(txt(trayCode), txt(materialCode), txt(labelDate)))
    }

    /** 全量清点行（远程，按时间倒序，最多 1000 条）。 */
    fun listCounts(baseUrl: String, token: String): Pair<List<CountRow>, String?> {
        val (rows, err) = query(
            baseUrl, token,
            "SELECT tray_code, material_code, label_date, quantity, created_at FROM count_records " +
                "ORDER BY created_at DESC LIMIT 1000",
            emptyList(),
        )
        if (err != null) return emptyList<CountRow>() to err
        return rows.mapNotNull { r ->
            if (r.size < 5) null
            else CountRow(r[0], r[1], r[2], r[3].toIntOrNull() ?: 0, r[4].toLongOrNull() ?: 0L)
        } to null
    }

    /** 执行一条写语句（CREATE / INSERT / REPLACE / DELETE）。成功返回 null，失败返回错误信息。 */
    private fun execute(baseUrl: String, token: String, sql: String, args: List<JSONObject>): String? {
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject()
                .put("sql", sql)
                .put("args", JSONArray(args))),
        ))
        val resp = post(baseUrl, token, body) ?: return "请求失败"
        val first = resp.optJSONArray("results")?.optJSONObject(0)
            ?: return "响应异常: ${resp.optString("error")}"
        return if (first.optString("type") == "ok") null
        else first.optJSONObject("error")?.optString("message") ?: "未知错误"
    }

    /** 执行一条查语句。返回（行单元格字符串表，错误信息），错误时行是空表。 */
    private fun query(baseUrl: String, token: String, sql: String, args: List<JSONObject>): Pair<List<List<String>>, String?> {
        val body = JSONObject().put("requests", JSONArray().put(
            JSONObject().put("type", "execute").put("stmt", JSONObject()
                .put("sql", sql)
                .put("args", JSONArray(args))),
        ))
        val resp = post(baseUrl, token, body) ?: return emptyList<List<String>>() to "请求失败"
        val first = resp.optJSONArray("results")?.optJSONObject(0)
            ?: return emptyList<List<String>>() to "响应异常: ${resp.optString("error")}"
        if (first.optString("type") != "ok") {
            return emptyList<List<String>>() to (first.optJSONObject("error")?.optString("message") ?: "未知错误")
        }
        val rowsJson = first.optJSONObject("response")?.optJSONObject("result")?.optJSONArray("rows")
            ?: return emptyList<List<String>>() to "响应异常：无 rows"
        val rows = mutableListOf<List<String>>()
        for (i in 0 until rowsJson.length()) {
            val rowJson = rowsJson.optJSONArray(i) ?: continue
            val cells = mutableListOf<String>()
            for (j in 0 until rowJson.length()) {
                cells += rowJson.optJSONObject(j)?.optString("value", "") ?: ""
            }
            rows += cells
        }
        return rows to null
    }

    private fun txt(v: String) = JSONObject().put("type", "text").put("value", v)

    private fun num(v: Long) = JSONObject().put("type", "integer").put("value", v.toString())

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
