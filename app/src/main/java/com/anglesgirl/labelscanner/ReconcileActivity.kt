package com.anglesgirl.labelscanner

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.anglesgirl.labelscanner.camera.CameraCaptureMode
import com.anglesgirl.labelscanner.camera.ImageIn
import com.anglesgirl.labelscanner.camera.PdfSlipRunner
import com.anglesgirl.labelscanner.camera.SlipOcrRunner
import com.anglesgirl.labelscanner.camera.StaticRecognizer
import com.anglesgirl.labelscanner.data.Barcode69Lookup
import com.anglesgirl.labelscanner.data.DbExecutor
import com.anglesgirl.labelscanner.data.RecordStore
import com.anglesgirl.labelscanner.data.ReconcileStore
import com.anglesgirl.labelscanner.data.SlipStore
import com.anglesgirl.labelscanner.model.LabelResult
import com.anglesgirl.labelscanner.model.ReconcileMatcher
import com.anglesgirl.labelscanner.model.SlipOcrParser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 对单匹配（vc71）：任意退货/退料单先变成对单表（应收清单），再逐台扫
 * 每台的物料号 + 序列号与单匹配计数，全部齐了无误才能确认签名放行。
 *
 * 导入复用现有单据 OCR（拍单据/相册/PDF → [SlipOcrRunner]/[PdfSlipRunner]
 * 原文 → [ReconcileMatcher.parseText]，内部回落 [SlipOcrParser.parseInboundTable]），
 * 也可粘贴文本/逐行手填；预览可改物料/数量/描述/仓位、可加删行。
 * 逐台采集复用现有单台识别：拍照识别（[StaticRecognizer]，条码+OCR，
 * 判定逻辑不动）与整板直播（[LiveScanActivity] EXTRA_BOARD_SCAN）。
 * 会话存本地 DB（[ReconcileStore]），每台落库，中途退出可恢复；
 * 确认时才按每 SN 一行写入库记录（[RecordStore.append]），不重复入库。
 */
class ReconcileActivity : AppCompatActivity() {

    private enum class Screen { LIST, CREATE, DETAIL }

    private var screen = Screen.LIST

    // ---- 详情（当前会话）状态 ----
    private var sessionId: Long = -1
    private var sessionTitle = ""
    private var sessionTray = ""
    private var sessionConfirmed = false
    private var sessionConfirmedAt = 0L
    private var matcher: ReconcileMatcher? = null
    private var feedback = ""
    private var confirming = false
    /** 上次单台识别到的值（缺字段时手动补录预填）。 */
    private var lastMaterial = ""
    private var lastSn = ""

    // ---- 新建（草稿）状态 ----
    private data class DraftRow(
        val etMaterial: EditText, val etQty: EditText,
        val etDesc: EditText, val etLocation: EditText,
        val row: LinearLayout,
    )
    private val draftRows = mutableListOf<DraftRow>()
    private var draftContainer: LinearLayout? = null
    private var draftTotals: TextView? = null
    private var draftStatus: TextView? = null
    private var etDraftTitle: EditText? = null
    private var etDraftTray: EditText? = null
    private var recognizingSlip = false

    private val lookup69Lazy = lazy { Barcode69Lookup(this) }
    private fun lookup69(): Barcode69Lookup = lookup69Lazy.value

    // 取图入口必须在构造阶段注册（同 SingleInboundActivity 的铁律）。
    private val slipImageIn = ImageIn(this) { uri -> onSlipImage(uri) }
    private val labelImageIn = ImageIn(this, CameraCaptureMode.INBOUND_LABEL) { uri -> onLabelImage(uri) }

    /** 整板直播返回：每台一行（SN/物料/日期/69/型号/待确认/日期来源），逐台过匹配判定。 */
    private val boardScan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK || screen != Screen.DETAIL) return@registerForActivityResult
        val rows = result.data?.getStringArrayListExtra(LiveScanActivity.EXTRA_BOARD_UNITS).orEmpty()
        if (rows.isEmpty()) {
            feedback = "整板没扫回台，靠近标签再扫"
            showDetail()
            return@registerForActivityResult
        }
        var accepted = 0
        val rejected = mutableListOf<String>()
        for (row in rows) {
            val f = row.split("\t")
            if (f.size < 6) continue
            val r = applyScanned(f[1], f[0], f[2], f[3], f[4], persist = true)
            if (r.accepted) accepted++ else rejected += "${f[0].ifBlank { "(无SN)" }}：${outcomeText(r, f[1], f[0])}"
        }
        feedback = "整板扫回 ${rows.size} 台，计入 $accepted 台" +
            (if (rejected.isNotEmpty()) "\n未计入 ${rejected.size} 台：\n" + rejected.take(10).joinToString("\n") else "") +
            "\n总进度 ${matcher?.totalReceived ?: 0}/${matcher?.totalExpected ?: 0}"
        showDetail()
    }

    /** PDF 单据：选 PDF → 逐页 OCR 原文 → 对单表解析（同单据批量入库）。 */
    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val tmp = SlipStore.newTempFile(this, "reconcile-slip.pdf")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
        } catch (_: Exception) {
            Toast.makeText(this, "读取 PDF 失败", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        if (!tmp.exists() || tmp.length() <= 0) {
            Toast.makeText(this, "读取 PDF 失败", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        setRecognizingSlip(true)
        PdfSlipRunner.runText(tmp) { text, opened ->
            setRecognizingSlip(false)
            if (isFinishing || isDestroyed) return@runText
            if (!opened) {
                draftStatus?.text = "PDF 打不开（可能已加密或损坏），换拍照或粘贴文本"
                return@runText
            }
            handleSlipText(text)
        }
    }

    /** 动态多帧扫单返回：共识行直接填预览。 */
    private val docLiveScan = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK || screen != Screen.CREATE) return@registerForActivityResult
        val rows = result.data?.getStringArrayListExtra(DocLiveScanActivity.EXTRA_LINES).orEmpty()
        val frameCount = result.data?.getIntExtra(DocLiveScanActivity.EXTRA_FRAMES, 0) ?: 0
        if (rows.isEmpty()) return@registerForActivityResult
        val lines = rows.mapNotNull { row ->
            val f = row.split("\t")
            if (f.size < 4) null
            else ReconcileMatcher.Line(f[0], f[1], f[2].toIntOrNull() ?: 0, f[3])
        }
        handleConsensusLines(lines, frameCount)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (screen == Screen.LIST) finish() else showList()
            }
        })
        val restoreId = savedInstanceState?.getLong(KEY_SESSION_ID, -1L) ?: -1L
        if (restoreId > 0) openSession(restoreId) else showList()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (screen == Screen.DETAIL && sessionId > 0) outState.putLong(KEY_SESSION_ID, sessionId)
    }

    // ================= 通用小控件 =================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun color(res: Int): Int = ContextCompat.getColor(this, res)

    private fun setScreen(content: LinearLayout) {
        val scroll = ScrollView(this).apply {
            addView(content)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
    }

    private fun screenRoot(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(24))
    }

    private fun titleView(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 22f
        setTypeface(null, android.graphics.Typeface.BOLD)
        setTextColor(color(R.color.ls_text))
    }

    private fun subView(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(color(R.color.ls_text_dim))
        setPadding(0, dp(4), 0, dp(12))
    }

    private fun actionBtn(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private fun btnRow(vararg buttons: Button): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEach { b ->
            b.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(b)
        }
    }

    private fun fmtTime(ms: Long): String =
        if (ms <= 0) "" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    // ================= 会话列表 =================

    private fun showList() {
        screen = Screen.LIST
        sessionId = -1
        matcher = null
        val root = screenRoot()
        root.addView(titleView("对单匹配"))
        root.addView(subView("先把单变成对单表，再逐台扫物料号+序列号对单，全部齐了才能确认签名"))
        root.addView(actionBtn("＋ 新建对单（拍单据 / 选图 / PDF / 粘贴 / 手填）") { showCreate() })
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        listBox.addView(TextView(this).apply { text = "正在加载…" })
        root.addView(listBox)
        setScreen(root)

        DbExecutor.run({ ReconcileStore.listSessions(this) }) { result ->
            if (screen != Screen.LIST || isFinishing || isDestroyed) return@run
            listBox.removeAllViews()
            val sessions = result.getOrDefault(emptyList())
            if (sessions.isEmpty()) {
                listBox.addView(TextView(this).apply {
                    text = "还没有对单会话，点上面新建一张单"
                    setTextColor(color(R.color.ls_text_dim))
                })
                return@run
            }
            for (s in sessions) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setBackgroundColor(color(if (s.confirmed) R.color.ls_warn_bg else R.color.ls_card))
                }
                val state = if (s.confirmed) "✅ 已确认 ${fmtTime(s.confirmedAt)}"
                    else "进行中 ${s.totalReceived}/${s.totalExpected} 台"
                card.addView(TextView(this).apply {
                    text = "${s.title.ifBlank { "对单 #${s.id}" }}\n$state · ${s.lineCount} 行 · 建于 ${fmtTime(s.createdAt)}"
                    textSize = 15f
                    setTextColor(color(R.color.ls_text))
                })
                card.setOnClickListener { openSession(s.id) }
                listBox.addView(card)
                val ops = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                ops.addView(actionBtn(if (s.confirmed) "查看" else "继续对单") { openSession(s.id) }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (!s.confirmed) {
                    ops.addView(actionBtn("删除") {
                        AlertDialog.Builder(this@ReconcileActivity)
                            .setTitle("删除这张对单？")
                            .setMessage("「${s.title}」已扫 ${s.totalReceived} 台，删除后不能恢复（还没入库，不影响已入库记录）。")
                            .setPositiveButton("删除") { _, _ ->
                                DbExecutor.run({ ReconcileStore.deleteSession(this, s.id) }) { showList() }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                }
                listBox.addView(ops)
                listBox.addView(TextView(this).apply { text = ""; textSize = 6f })
            }
        }
    }

    // ================= 新建：导入 + 预览 =================

    private fun showCreate() {
        screen = Screen.CREATE
        draftRows.clear()
        val root = screenRoot()
        root.addView(titleView("新建对单"))
        root.addView(subView("导入单据生成应收清单，预览核对每行物料/数量，可改可加删行，确认后开始逐台对单"))

        root.addView(TextView(this).apply { text = "单名 / 单号（入库时作单据号）"; textSize = 14f })
        etDraftTitle = EditText(this).apply {
            hint = "如 费用性退料申请单 20261228"
            setText("对单 " + SimpleDateFormat("yyyyMMddHHmm", Locale.getDefault()).format(Date()))
        }
        root.addView(etDraftTitle)
        root.addView(TextView(this).apply { text = "托盘号（可选，确认入库时带上）"; textSize = 14f })
        etDraftTray = EditText(this).apply { hint = "可空，之后在对单页也能填" }
        root.addView(etDraftTray)

        root.addView(btnRow(
            actionBtn("📷 拍照") { slipImageIn.takePhoto() },
            actionBtn("文档扫描") { slipImageIn.scanDocument() },
            actionBtn("相册选图") { slipImageIn.pickGallery() },
            actionBtn("选 PDF") { pickPdf.launch(arrayOf("application/pdf")) },
        ))
        root.addView(btnRow(
            actionBtn("🎥 动态多帧扫单") {
                docLiveScan.launch(Intent(this, DocLiveScanActivity::class.java))
            },
            actionBtn("粘贴文本") { showPasteDialog() },
            actionBtn("手动加一行") { addDraftRow("", 0, "", "") },
        ))

        draftStatus = TextView(this).apply {
            text = "拍单据/选图/PDF 自动读行，或粘贴文本、手动加行"
            textSize = 14f
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(draftStatus)
        draftTotals = TextView(this).apply {
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, dp(4), 0, 0)
        }
        root.addView(draftTotals)

        draftContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(draftContainer)

        root.addView(actionBtn("生成对单表，开始逐台对单") { confirmCreate() })
        root.addView(actionBtn("返回列表") { showList() })
        setScreen(root)
        addDraftRow("", 0, "", "")
        updateDraftTotals()
    }

    private fun setRecognizingSlip(v: Boolean) {
        recognizingSlip = v
        if (v) draftStatus?.text = "正在识别单据…"
    }

    private fun onSlipImage(uri: Uri) {
        if (screen != Screen.CREATE) return
        val tmp = SlipStore.newTempFile(this, "reconcile-slip.jpg")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
        } catch (_: Exception) {
            Toast.makeText(this, "读取图片失败", Toast.LENGTH_SHORT).show()
            return
        }
        if (!tmp.exists() || tmp.length() <= 0) {
            Toast.makeText(this, "读取图片失败", Toast.LENGTH_SHORT).show()
            return
        }
        setRecognizingSlip(true)
        // 拍照/选图也走多帧共识：同图三变体 OCR，数量重复一致才定。
        SlipOcrRunner.runConsensus(tmp) { lines, frameCount ->
            setRecognizingSlip(false)
            if (isFinishing || isDestroyed || screen != Screen.CREATE) return@runConsensus
            handleConsensusLines(lines, frameCount)
        }
    }

    /** 多帧共识行填预览；数量没定下的行留空手填。 */
    private fun handleConsensusLines(lines: List<ReconcileMatcher.Line>, frameCount: Int) {
        if (lines.isEmpty()) {
            draftStatus?.text = "没读到物料行，请重拍清楚一点，或动态多帧扫单/粘贴文本/手动加行"
            return
        }
        draftRows.clear()
        draftContainer?.removeAllViews()
        for (line in lines) addDraftRow(line.materialCode, line.expected, line.description, line.location)
        val missingQty = lines.count { it.expected <= 0 }
        draftStatus?.text = "多帧共识 $frameCount 帧读到 ${lines.size} 行" +
            (if (missingQty > 0) "，其中 $missingQty 行数量未多帧一致，请手填" else "，数量全部多帧一致") +
            "，核对每行物料/数量后生成对单表"
        updateDraftTotals()
    }

    /** 单据 OCR/粘贴原文 → 对单表行填进预览（替换现有草稿行）。 */
    private fun handleSlipText(text: String) {
        if (text.isBlank()) {
            draftStatus?.text = "单据上没有读到文字，重拍或粘贴文本/手动加行"
            return
        }
        val lines = runCatching { ReconcileMatcher.parseText(text) }.getOrDefault(emptyList())
        if (lines.isEmpty()) {
            draftStatus?.text = "没读到物料行，请重拍清楚一点，或粘贴文本/手动加行"
            return
        }
        draftRows.clear()
        draftContainer?.removeAllViews()
        for (line in lines) addDraftRow(line.materialCode, line.expected, line.description, line.location)
        val table = runCatching { SlipOcrParser.parseInboundTable(text) }.getOrNull()
        val info = buildList {
            if (!table?.department.isNullOrBlank()) add("部门 ${table?.department}")
            if (!table?.factory.isNullOrBlank()) add("工厂 ${table?.factory}")
            if (!table?.date.isNullOrBlank()) add("日期 ${table?.date}")
        }.joinToString(" · ")
        val missingQty = lines.count { it.expected <= 0 }
        draftStatus?.text = "读到 ${lines.size} 行" +
            (if (info.isNotBlank()) "（$info）" else "") +
            (if (missingQty > 0) "，其中 $missingQty 行数量没读到，请手填" else "") +
            "，核对每行物料/数量后生成对单表"
        updateDraftTotals()
    }

    private fun showPasteDialog() {
        val et = EditText(this).apply {
            hint = "每行：物料编码 描述 数量（如 301107200901 打印机 ×2）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 6
            gravity = android.view.Gravity.TOP
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴单据文本")
            .setView(et)
            .setPositiveButton("解析") { _, _ -> handleSlipText(et.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun addDraftRow(material: String, qty: Int, desc: String, location: String) {
        val container = draftContainer ?: return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            setBackgroundColor(color(R.color.ls_card))
        }
        val line1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val etMaterial = EditText(this).apply {
            hint = "物料编码"
            setText(material)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f)
        }
        val etQty = EditText(this).apply {
            hint = "应收数量"
            inputType = InputType.TYPE_CLASS_NUMBER
            if (qty > 0) setText(qty.toString())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f)
        }
        val btnDel = Button(this).apply { text = "删行" }
        line1.addView(etMaterial); line1.addView(etQty); line1.addView(btnDel)
        val line2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val etDesc = EditText(this).apply {
            hint = "描述（可空）"
            setText(desc)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f)
        }
        val etLocation = EditText(this).apply {
            hint = "仓位（可空）"
            setText(location)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f)
        }
        line2.addView(etDesc); line2.addView(etLocation)
        row.addView(line1); row.addView(line2)
        container.addView(row)
        val draft = DraftRow(etMaterial, etQty, etDesc, etLocation, row)
        draftRows += draft
        btnDel.setOnClickListener {
            draftRows.remove(draft)
            container.removeView(row)
            updateDraftTotals()
        }
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = updateDraftTotals()
        }
        etMaterial.addTextChangedListener(watcher)
        etQty.addTextChangedListener(watcher)
    }

    private fun draftLines(): List<ReconcileMatcher.Line> = draftRows.mapNotNull { d ->
        val material = d.etMaterial.text.toString().trim()
        if (material.isEmpty()) null else ReconcileMatcher.Line(
            materialCode = SlipOcrParser.normalizeMaterial(material),
            description = d.etDesc.text.toString().trim(),
            expected = d.etQty.text.toString().trim().toIntOrNull() ?: 0,
            location = d.etLocation.text.toString().trim(),
        )
    }

    private fun updateDraftTotals() {
        val lines = draftLines()
        draftTotals?.text = "共 ${lines.size} 行 · 应收总台数 ${lines.sumOf { it.expected.coerceAtLeast(0) }} 台"
    }

    private fun confirmCreate() {
        if (recognizingSlip) {
            Toast.makeText(this, "单据还在识别，等读完再生成", Toast.LENGTH_SHORT).show()
            return
        }
        val lines = draftLines()
        if (lines.isEmpty()) {
            Toast.makeText(this, "还没有物料行，先导入单据或手动加行", Toast.LENGTH_LONG).show()
            return
        }
        val bad = lines.firstOrNull { it.expected <= 0 }
        if (bad != null) {
            Toast.makeText(this, "物料 ${bad.materialCode} 的应收数量不对，请手填", Toast.LENGTH_LONG).show()
            return
        }
        val title = etDraftTitle?.text?.toString()?.trim().orEmpty()
            .ifBlank { "对单 " + SimpleDateFormat("yyyyMMddHHmm", Locale.getDefault()).format(Date()) }
        val tray = etDraftTray?.text?.toString()?.trim().orEmpty()
        DbExecutor.run({ ReconcileStore.createSession(this, title, tray, lines) }) { result ->
            result.onSuccess { id -> openSession(id) }
                .onFailure { Toast.makeText(this, "生成对单表失败：${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    // ================= 详情：逐台对单 =================

    private fun openSession(id: Long) {
        DbExecutor.run({ ReconcileStore.loadSession(this, id) }) { result ->
            if (isFinishing || isDestroyed) return@run
            val data = result.getOrNull()
            if (data == null) {
                Toast.makeText(this, "这张对单找不到了", Toast.LENGTH_SHORT).show()
                showList()
                return@run
            }
            sessionId = data.session.id
            sessionTitle = data.session.title
            sessionTray = data.session.trayCode
            sessionConfirmed = data.session.confirmed
            sessionConfirmedAt = data.session.confirmedAt
            matcher = ReconcileMatcher(data.lines, data.units)
            feedback = if (sessionConfirmed) "✅ 已确认签名 ${fmtTime(sessionConfirmedAt)}，只读查看"
                else "逐台扫标签：物料号+序列号都识别到才计入"
            showDetail()
        }
    }

    private fun showDetail() {
        val m = matcher ?: return
        screen = Screen.DETAIL
        val root = screenRoot()
        root.addView(titleView(sessionTitle.ifBlank { "对单匹配" }))
        val progress = "总进度 ${m.totalReceived}/${m.totalExpected} 台 · ${m.lines.size} 行" +
            if (sessionConfirmed) " · ✅ 已确认 ${fmtTime(sessionConfirmedAt)}" else ""
        root.addView(subView(progress))

        if (feedback.isNotBlank()) {
            root.addView(TextView(this).apply {
                text = feedback
                textSize = 15f
                setTextColor(color(R.color.ls_text))
                setBackgroundColor(color(R.color.ls_warn_bg))
                setPadding(dp(10), dp(8), dp(10), dp(8))
            })
        }

        if (!sessionConfirmed) {
            root.addView(btnRow(
                actionBtn("📷 扫一台") { labelImageIn.takePhoto() },
                actionBtn("文档扫描") { labelImageIn.scanDocument() },
                actionBtn("相册") { labelImageIn.pickGallery() },
            ))
            root.addView(btnRow(
                actionBtn("扫整板（多台一起）") {
                    boardScan.launch(
                        Intent(this, LiveScanActivity::class.java)
                            .putExtra(LiveScanActivity.EXTRA_TITLE, "对单扫整板")
                            .putExtra(LiveScanActivity.EXTRA_BOARD_SCAN, true)
                    )
                },
                actionBtn("手动录入一台") { showManualUnitDialog() },
            ))
            val trayRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            trayRow.addView(TextView(this).apply {
                text = "托盘号"
                textSize = 15f
                setPadding(0, dp(12), dp(8), 0)
            })
            val etTray = EditText(this).apply {
                hint = "可选，确认入库时带上"
                setText(sessionTray)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            etTray.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    sessionTray = s?.toString()?.trim().orEmpty()
                    val id = sessionId
                    DbExecutor.run({ ReconcileStore.updateTrayCode(this@ReconcileActivity, id, sessionTray) }) {}
                }
            })
            trayRow.addView(etTray)
            root.addView(trayRow)
        } else if (sessionTray.isNotBlank()) {
            root.addView(TextView(this).apply { text = "托盘号：$sessionTray"; textSize = 14f })
        }

        // 确认签名：全部齐才解锁；未齐禁用并显示差哪些行。
        val missing = m.missingLines()
        val btnConfirm = Button(this).apply {
            text = when {
                sessionConfirmed -> "✅ 已确认签名 ${fmtTime(sessionConfirmedAt)}"
                m.isComplete -> "✅ 全部齐了，确认签名放行（入库 ${m.totalExpected} 台）"
                else -> "确认签名（还差 ${missing.sumOf { it.second }} 台，未齐不能确认）"
            }
            isEnabled = !sessionConfirmed && m.isComplete && !confirming
            setOnClickListener { confirmSign() }
        }
        root.addView(btnConfirm)
        if (!sessionConfirmed && missing.isNotEmpty()) {
            root.addView(TextView(this).apply {
                text = "还差：" + missing.joinToString("；") { (idx, left) ->
                    "第${idx + 1}行 ${m.lines[idx].normalizedMaterial} 差 $left 台"
                }
                textSize = 13f
                setTextColor(color(R.color.ls_warn))
                setPadding(0, dp(4), 0, 0)
            })
        }

        // 对单表：每行 物料/描述/仓位/应收/已收/差额/状态。
        root.addView(TextView(this).apply {
            text = "对单表"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(6))
        })
        m.lines.forEachIndexed { idx, line ->
            val received = m.receivedOnLine(idx)
            val status = when (m.lineStatus(idx)) {
                ReconcileMatcher.LineStatus.NOT_STARTED -> "未开始"
                ReconcileMatcher.LineStatus.IN_PROGRESS -> "进行中"
                ReconcileMatcher.LineStatus.COMPLETE -> "✅ 已齐"
            }
            val bg = when (m.lineStatus(idx)) {
                ReconcileMatcher.LineStatus.COMPLETE -> R.color.ls_warn_bg
                else -> R.color.ls_card
            }
            root.addView(TextView(this).apply {
                text = "第${idx + 1}行 ${line.normalizedMaterial}" +
                    (if (line.description.isNotBlank()) "\n${line.description}" else "") +
                    (if (line.location.isNotBlank()) "\n仓位 ${line.location}" else "") +
                    "\n应收 ${line.expected} · 已收 $received · 差 ${m.remainingOnLine(idx)} · $status"
                textSize = 14f
                setTextColor(color(R.color.ls_text))
                setBackgroundColor(color(bg))
                setPadding(dp(10), dp(8), dp(10), dp(8))
            })
            root.addView(TextView(this).apply { text = ""; textSize = 4f })
        }

        // 已扫 SN 清单：可查看、可撤销误扫一台（已确认只读）。
        root.addView(TextView(this).apply {
            text = "已扫序列号（${m.units.size} 台）"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(6))
        })
        if (m.units.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "还没扫到台"
                setTextColor(color(R.color.ls_text_dim))
            })
        }
        for (unit in m.units) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setBackgroundColor(color(R.color.ls_card))
            }
            row.addView(TextView(this).apply {
                text = "${unit.serialNumber}\n物料 ${unit.materialCode} · 第${unit.lineIndex + 1}行" +
                    (if (unit.productionDate.isNotBlank()) " · ${unit.productionDate}" else "") +
                    (if (unit.model.isNotBlank()) " · ${unit.model}" else "")
                textSize = 13f
                setTextColor(color(R.color.ls_text))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (!sessionConfirmed) {
                row.addView(actionBtn("撤销") { undoUnit(unit.serialNumber) })
            }
            root.addView(row)
            root.addView(TextView(this).apply { text = ""; textSize = 4f })
        }

        root.addView(actionBtn("返回对单列表") { showList() })
        setScreen(root)
    }

    /** 单台拍照识别：复用现有识别（条码+OCR），结果过匹配判定。 */
    private fun onLabelImage(uri: Uri) {
        if (screen != Screen.DETAIL || sessionConfirmed) return
        feedback = "识别中…"
        showDetail()
        StaticRecognizer.recognizeUri(
            resolver = contentResolver, uri = uri,
            lookup69 = { ean -> lookup69().lookup(ean) },
            onResult = { result ->
                runOnUiThread {
                    if (isFinishing || isDestroyed || screen != Screen.DETAIL) return@runOnUiThread
                    lastMaterial = result.materialCode
                    lastSn = result.serialNumber
                    val r = applyScanned(
                        result.materialCode, result.serialNumber,
                        result.productionDate, result.ean69, result.model, persist = true,
                    )
                    feedback = outcomeText(r, result.materialCode, result.serialNumber) +
                        "\n总进度 ${matcher?.totalReceived ?: 0}/${matcher?.totalExpected ?: 0}"
                    showDetail()
                }
            },
            onError = { msg ->
                runOnUiThread {
                    if (isFinishing || isDestroyed || screen != Screen.DETAIL) return@runOnUiThread
                    feedback = "识别失败：$msg，可重扫或手动录入一台"
                    showDetail()
                }
            },
        )
    }

    /**
     * 一台过匹配判定：物料缺失时用 69 码反查补（现有口径），
     * 计入成功立即落库（中途退出可恢复）。判定规则全在 [ReconcileMatcher]。
     */
    private fun applyScanned(
        materialRaw: String, snRaw: String, date: String, eanRaw: String, modelRaw: String,
        persist: Boolean,
    ): ReconcileMatcher.ScanResult {
        val m = matcher ?: return ReconcileMatcher.ScanResult(ReconcileMatcher.Outcome.MISSING_MATERIAL)
        var material = materialRaw.trim()
        var ean = eanRaw.trim()
        var model = modelRaw.trim()
        // 物料框里是 69 码（13 位 69 开头）：当 69 码反查真物料，不直接拿去对单。
        if (material.length == 13 && material.startsWith("69")) {
            if (ean.isBlank()) ean = material
            material = ""
        }
        if (material.isBlank() && ean.isNotBlank()) {
            lookup69().lookupEntry(ean)?.let { entry ->
                material = SlipOcrParser.normalizeMaterial(entry.materialCode)
                if (model.isBlank()) model = entry.model
            }
        }
        val r = m.scan(material, snRaw, date, ean, model)
        if (r.accepted && persist) {
            val id = sessionId
            val unit = r.unit!!
            DbExecutor.run({ ReconcileStore.addUnit(this, id, unit) }) {}
        }
        return r
    }

    /** 即时反馈文案：哪行、还差几台 / 为什么没计入。 */
    private fun outcomeText(r: ReconcileMatcher.ScanResult, materialRaw: String, snRaw: String): String {
        return when (r.outcome) {
            ReconcileMatcher.Outcome.ACCEPTED ->
                "✅ 计入第${r.lineIndex + 1}行 ${r.unit?.materialCode} SN ${r.unit?.serialNumber}" +
                    if (r.remainingOnLine > 0) "，该行还差 ${r.remainingOnLine} 台" else "，该行已齐 ✅"
            ReconcileMatcher.Outcome.MISSING_MATERIAL ->
                "⚠️ 没识别到物料号（SN ${snRaw.ifBlank { "也缺" }}），不计数。靠近物料条码重扫，或手动录入补齐"
            ReconcileMatcher.Outcome.MISSING_SN ->
                "⚠️ 没识别到序列号（物料 ${materialRaw.ifBlank { "也缺" }}），不计数。靠近序列号条码重扫，或手动录入补齐"
            ReconcileMatcher.Outcome.DUPLICATE_SN ->
                "⚠️ SN ${snRaw.trim()} 已扫过，重复不计数"
            ReconcileMatcher.Outcome.NOT_IN_SLIP ->
                "⛔ 物料 ${SlipOcrParser.normalizeMaterial(materialRaw.trim())} 不在单内，不计入（SN ${snRaw.trim()}）"
            ReconcileMatcher.Outcome.OVER_QUANTITY ->
                "⛔ 物料 ${SlipOcrParser.normalizeMaterial(materialRaw.trim())} 已收满，再扫是超量，不计入（SN ${snRaw.trim()}）"
        }
    }

    private fun showManualUnitDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val etMaterial = EditText(this).apply {
            hint = "物料编码（10/12 位，或 69 码）"
            setText(lastMaterial)
        }
        val etSn = EditText(this).apply {
            hint = "序列号 SN"
            setText(lastSn)
        }
        box.addView(etMaterial)
        box.addView(etSn)
        AlertDialog.Builder(this)
            .setTitle("手动录入一台")
            .setView(box)
            .setPositiveButton("计入对单") { _, _ ->
                val material = etMaterial.text.toString()
                val sn = etSn.text.toString()
                lastMaterial = material.trim(); lastSn = sn.trim()
                val r = applyScanned(material, sn, "", "", "", persist = true)
                feedback = outcomeText(r, material, sn) +
                    "\n总进度 ${matcher?.totalReceived ?: 0}/${matcher?.totalExpected ?: 0}"
                if (r.accepted) { lastMaterial = ""; lastSn = "" }
                showDetail()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun undoUnit(sn: String) {
        val m = matcher ?: return
        AlertDialog.Builder(this)
            .setTitle("撤销这一台？")
            .setMessage("SN $sn 将从对单里移除，计数回退（还没入库）。")
            .setPositiveButton("撤销") { _, _ ->
                val removed = m.undo(sn)
                if (removed != null) {
                    val id = sessionId
                    DbExecutor.run({ ReconcileStore.removeUnit(this, id, removed.serialNumber) }) {}
                    feedback = "已撤销 SN ${removed.serialNumber}，第${removed.lineIndex + 1}行还差 ${m.remainingOnLine(removed.lineIndex)} 台"
                }
                showDetail()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 确认签名：全部齐才可点。确认时才入库（每 SN 一行，带单据号/托盘），
     * RecordStore 按 SN upsert，重复确认不会重复入库；会话标记已完成+确认时间。
     */
    private fun confirmSign() {
        val m = matcher ?: return
        if (sessionConfirmed || confirming || !m.isComplete) return
        AlertDialog.Builder(this)
            .setTitle("确认签名放行？")
            .setMessage(
                "「$sessionTitle」共 ${m.lines.size} 行 ${m.totalExpected} 台已全部对齐。\n" +
                    "确认后 ${m.totalExpected} 台按每 SN 一行入库" +
                    (if (sessionTray.isNotBlank()) "（托盘 $sessionTray）" else "") +
                    "，会话标记已完成、只读查看，不能再改。"
            )
            .setPositiveButton("确认签名") { _, _ ->
                confirming = true
                showDetail()
                val id = sessionId
                val title = sessionTitle.ifBlank { "对单 #$id" }
                val tray = sessionTray
                val units = m.units
                DbExecutor.run({
                    val records = units.map { u ->
                        LabelResult(
                            serialNumber = u.serialNumber,
                            materialCode = u.materialCode,
                            quantity = 1,
                            productionDate = u.productionDate,
                            ean69 = u.ean69,
                            model = u.model,
                            trayCode = tray,
                            slipNo = title,
                        )
                    }
                    RecordStore.append(this, records)
                    // 69↔物料↔型号对照表顺带学习（同单条/整板保存口径，learn 自带防污染）。
                    units.filter { it.ean69.isNotBlank() }
                        .forEach { lookup69().learn(it.ean69, it.materialCode, it.model) }
                    ReconcileStore.markConfirmed(this, id, System.currentTimeMillis())
                }) { result ->
                    confirming = false
                    if (isFinishing || isDestroyed) return@run
                    result.onSuccess {
                        Toast.makeText(this, "已确认签名，${units.size} 台已入库", Toast.LENGTH_LONG).show()
                        openSession(id)
                    }.onFailure {
                        feedback = "确认入库失败：${it.message}，数据还在，可重试确认"
                        showDetail()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    companion object {
        private const val KEY_SESSION_ID = "reconcile_session_id"
    }
}
