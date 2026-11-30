package com.anglesgirl.labelscanner

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.anglesgirl.labelscanner.data.CountStore
import com.anglesgirl.labelscanner.data.DbExecutor
import com.anglesgirl.labelscanner.export.Exporter

/**
 * 📋 非 WMS 清点：按（托盘号，物料编码，标签日期）记数，只记数不动结存。
 * 本地 SQLite 是工作副本，打开时后台同步一次（先推脏数据与删除墓碑再拉远程），
 * 同步失败只影响远程存档，本地照常看照常记。
 * 长按一行可删除（二次确认；删本地行并记墓碑，同步时删远程行）。
 */
class CountActivity : AppCompatActivity() {

    private lateinit var etSearch: EditText
    private lateinit var tvStatus: TextView
    private lateinit var listCount: ListView
    private lateinit var tvEmpty: TextView

    private var allCounts: List<CountStore.CountRow> = emptyList()
    private var searchQuery = ""
    private var syncMessage: String? = null
    private var refreshGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_count)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        etSearch = findViewById(R.id.etCountSearch)
        tvStatus = findViewById(R.id.tvCountStatus)
        listCount = findViewById(R.id.listCount)
        tvEmpty = findViewById(R.id.tvCountEmpty)

        findViewById<Button>(R.id.btnCountSearch).setOnClickListener {
            searchQuery = etSearch.text.toString().trim()
            render()
        }
        findViewById<Button>(R.id.btnCountAdd).setOnClickListener {
            startActivity(Intent(this, CountRegisterActivity::class.java))
        }
        findViewById<Button>(R.id.btnCountSync).setOnClickListener { syncNow() }
        findViewById<Button>(R.id.btnCountExport).setOnClickListener { exportCounts() }

        // 长按删除：二次确认，删本地行并记墓碑（同步时删远程行）。
        listCount.setOnItemLongClickListener { _, _, position, _ ->
            val row = allCounts.getOrNull(position) ?: return@setOnItemLongClickListener true
            confirmDelete(row)
            true
        }

        refreshLocal()
        syncNow()
    }

    override fun onResume() {
        super.onResume()
        refreshLocal() // 从登记页返回后刷新
    }

    /** 本地加载移后台线程；gen 计数丢弃过期结果（如返回本页时旧加载仍在跑）。 */
    private fun refreshLocal() {
        val gen = ++refreshGen
        DbExecutor.run({
            CountStore.listCounts(this@CountActivity, searchQuery)
        }) { result ->
            if (gen != refreshGen) return@run
            result.onSuccess { rows ->
                allCounts = rows
                render()
            }.onFailure {
                Toast.makeText(this@CountActivity, "加载失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 全量同步（先推脏数据与墓碑删除再拉远程），失败只改状态行，不动本地数据。 */
    private fun syncNow() {
        syncMessage = "正在同步远程数据库…"
        render()
        DbExecutor.run({ CountStore.syncAll(this@CountActivity) }) { result ->
            result.onSuccess { err ->
                syncMessage = if (err == null) "已同步远程数据库" else "同步失败：$err（仅本地数据）"
                refreshLocal()
            }.onFailure {
                syncMessage = "同步失败：${it.message}（仅本地数据）"
                render()
            }
        }
    }

    /** 导出清点表：全部清点行（不跟搜索框过滤走，导的是整体数量清点），单表 xlsx。 */
    private fun exportCounts() {
        syncMessage = "正在导出清点表…"
        render()
        DbExecutor.run({ CountStore.listCounts(this@CountActivity, "") }) { result ->
            result.onSuccess { rows ->
                syncMessage = null
                render()
                if (rows.isEmpty()) {
                    Toast.makeText(this@CountActivity, "暂无清点记录", Toast.LENGTH_SHORT).show()
                    return@onSuccess
                }
                val uri = Exporter.exportCounts(this@CountActivity, rows)
                if (uri == null) {
                    Toast.makeText(this@CountActivity, "导出失败", Toast.LENGTH_SHORT).show()
                    return@onSuccess
                }
                val total = rows.sumOf { it.quantity }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "数量清点（${rows.size} 条，合计 $total 个）")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "导出清点表（Excel）"))
            }.onFailure {
                syncMessage = null
                render()
                Toast.makeText(this@CountActivity, "导出失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 删除确认（长按行与行内「删除」按钮共用）：二次确认，删本地行并记墓碑。 */
    private fun confirmDelete(row: CountStore.CountRow) {
        AlertDialog.Builder(this)
            .setTitle("删除清点记录")
            .setMessage("删除后不可恢复：\n${row.materialCode} · ${formatDate(row.labelDate)} · ×${row.quantity}\n托盘 ${row.trayCode}")
            .setPositiveButton("删除") { _, _ -> deleteRow(row) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteRow(row: CountStore.CountRow) {
        DbExecutor.run({ CountStore.deleteCount(this@CountActivity, row) }) { result ->
            result.onSuccess {
                Toast.makeText(this@CountActivity, "已删除", Toast.LENGTH_SHORT).show()
                refreshLocal()
                // 删完后台把墓碑推到远程；失败留墓碑，下次同步再删。
                DbExecutor.run({ CountStore.pushDelete(this@CountActivity, row) }) { _ -> }
            }.onFailure {
                Toast.makeText(this@CountActivity, "删除失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun render() {
        tvStatus.text = if (syncMessage != null) {
            "$syncMessage（清点 ${allCounts.size} 条）"
        } else {
            "清点 ${allCounts.size} 条"
        }
        tvEmpty.visibility = if (allCounts.isEmpty()) View.VISIBLE else View.GONE
        tvEmpty.text = "暂无清点记录，点“新增清点”开始记数"
        listCount.adapter = object : ArrayAdapter<CountStore.CountRow>(this, 0, allCounts) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: LayoutInflater.from(this@CountActivity)
                    .inflate(R.layout.item_count_row, parent, false)
                val row = getItem(position) ?: return view
                view.findViewById<TextView>(R.id.tvCountMain).text =
                    "${row.materialCode}  ×${row.quantity}"
                val dirtyMark = if (row.dirty) " · 未同步" else ""
                view.findViewById<TextView>(R.id.tvCountSub).text =
                    "托盘 ${row.trayCode} · 日期 ${formatDate(row.labelDate)} · ${formatTime(row.createdAt)}$dirtyMark"
                view.findViewById<TextView>(R.id.tvCountDelete).setOnClickListener {
                    confirmDelete(row)
                }
                return view
            }
        }
    }

    /** yyyymmdd → yyyy-MM-dd；19000101 显示“无日期”。 */
    private fun formatDate(yyyymmdd: String): String {
        if (yyyymmdd == CountStore.DATE_UNKNOWN) return "无日期"
        if (yyyymmdd.length == 8 && yyyymmdd.all { it.isDigit() }) {
            return "${yyyymmdd.substring(0, 4)}-${yyyymmdd.substring(4, 6)}-${yyyymmdd.substring(6, 8)}"
        }
        return yyyymmdd
    }

    private fun formatTime(millis: Long): String {
        return try {
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(millis))
        } catch (_: Exception) {
            ""
        }
    }
}
