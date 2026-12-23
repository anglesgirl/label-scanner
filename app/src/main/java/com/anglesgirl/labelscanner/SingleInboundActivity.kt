package com.anglesgirl.labelscanner

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.anglesgirl.labelscanner.camera.StaticRecognizer
import com.anglesgirl.labelscanner.data.Barcode69Lookup
import com.anglesgirl.labelscanner.data.DbExecutor
import com.anglesgirl.labelscanner.data.RecordStore
import com.anglesgirl.labelscanner.model.LabelParser
import com.anglesgirl.labelscanner.model.LabelResult
import com.anglesgirl.labelscanner.util.AmbiguousChar
import com.anglesgirl.labelscanner.util.LastSavedHint
import com.anglesgirl.labelscanner.util.TrayPrefs
import java.io.File

/**
 * 📋 单条入库：一箱一码 / 单品标签；可多条 SN；散货 69 码远程反查物料。
 * 与单箱入库同风格：识别三入口 + 字段补扫 + 已识别条码点选用途。
 */
class SingleInboundActivity : AppCompatActivity() {

    private lateinit var etMaterial: EditText
    private lateinit var etTrayCode: EditText
    private lateinit var etDate: EditText
    private lateinit var etSn: EditText
    /**
     * 合并后：物料编码与 69 码共用同一个输入框。
     *
     * 用户要求"把他们两个合并，给个按钮切换显示物料编码、切换显示 69 码"——
     * 两者一一对应，并排占两个框没有意义；切到哪个视图，框里就显示哪个。
     */
    private var showingEan69 = false

    /** 最近识别/输入到的 69 码。切到物料视图时它不显示，但保存时仍要用。 */
    private var recognizedEan69 = ""
    private var recognizedModel = ""
    private var eanMismatchWarning = ""

    /**
     * 69 码与物料比对（与单箱页同规则）：对照表有此 69 码时，
     * 型号补进 recognizedModel；对照物料与识别物料不一致 → 警告提示人工核对，不自动覆盖。
     * 返回警告文案（无警告为空串）。
     */
    private fun crossCheckEan(ean: String, material: String): String {
        eanMismatchWarning = ""
        if (ean.isBlank()) return ""
        val entry = lookup69().lookupEntry(ean) ?: return ""
        if (recognizedModel.isBlank() && entry.model.isNotBlank()) recognizedModel = entry.model
        fun norm(v: String) = if (v.length == 10) v + "01" else v
        val m = material.trim()
        if (m.isNotEmpty() && norm(entry.materialCode) != norm(m)) {
            eanMismatchWarning = "⚠️ 69码对应物料 ${norm(entry.materialCode)} 与识别物料 ${norm(m)} 不一致，请核对"
        }
        return eanMismatchWarning
    }

    /**
     * 当前有效的 69 码值。
     *
     * 框里本身就是 13 位 69 码时直接认（OCR/手输进物料视图也会这样）——
     * 之前只认暂存值，框里明明有 69 码，点「查」却报“先输入/扫描 69 商品码”，
     * 保存时 ean69 也是空的，对照表也学不到这条。
     */
    private val currentEan69: String
        get() {
            val field = etMaterial.text.toString().trim()
            if (field.length == 13 && field.startsWith("69")) return field
            return if (showingEan69) field else recognizedEan69
        }
    private lateinit var llSnList: LinearLayout
    private lateinit var llCodeCandidates: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var tvTrayCount: TextView

    private val snList = mutableListOf<String>()

    /**
     * 整板采集的台列表（每台独立物料/日期，与共享字段互不相干）。
     * 非空时保存走整板路径：按台存，物料缺失的台不存、留在列表待补。
     */
    private data class BoardRow(
        var sn: String, var material: String, var date: String,
        var ean69: String, var model: String, var pending: String,
        /** 日期来源：board=整板共识，single=一票定，空=实测多票/自证/人工（强证据）。 */
        var dateSource: String = "",
    ) {
        val dateWeak: Boolean get() = dateSource == "board" || dateSource == "single"
        /** 证据强度：强证据 3 > 一票实测 2 > 共识传播 1 > 无日期 0。重扫覆盖按此比。 */
        val dateStrength: Int get() = when {
            date.isBlank() -> 0
            dateSource == "board" -> 1
            dateSource == "single" -> 2
            else -> 3
        }
    }
    private val boardRows = mutableListOf<BoardRow>()
    private lateinit var llBoardList: LinearLayout

    /** 整板直播返回：每台一行带回，69 反查补物料/互查警告，合并进台列表（同 SN 更新）。 */
    private val boardScan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val rows = result.data?.getStringArrayListExtra(LiveScanActivity.EXTRA_BOARD_UNITS).orEmpty()
        var added = 0
        for (row in rows) {
            val f = row.split("\t")
            if (f.size < 6 || f[0].isBlank()) continue
            var material = f[1]; val date = f[2]; val ean = f[3]; var model = f[4]
            var pending = f[5]; val dateSource = f.getOrNull(6).orEmpty()
            if (ean.isNotBlank()) {
                val entry = lookup69().lookupEntry(ean)
                if (entry != null) {
                    if (model.isBlank()) model = entry.model
                    val mNorm = if (entry.materialCode.length == 10) entry.materialCode + "01" else entry.materialCode
                    when {
                        material.isBlank() -> { material = mNorm; pending = pending.replace("material", "").trim(',') }
                        material != mNorm -> pending = (pending + ",69不一致").trim(',')
                    }
                }
            }
            val existing = boardRows.firstOrNull { it.sn == f[0] }
            if (existing == null) {
                boardRows += BoardRow(f[0], material, date, ean, model, pending, dateSource); added++
            } else {
                // 重扫同一板：新值补旧空缺，已定字段不被空值冲掉。
                // 日期按证据强度覆盖（vc66 修自封口）：实测多票推翻一票/共识，
                // 一票实测推翻共识；同强度不同日期分不清谁对，保留旧值并标
                // 待确认拦截保存，点卡人工定；弱证据不冲强证据。
                if (existing.material.isBlank()) existing.material = material
                var dateConflict = false
                if (date.isNotBlank()) {
                    val newStrength = when (dateSource) {
                        "board" -> 1; "single" -> 2; else -> 3
                    }
                    when {
                        existing.date.isBlank() || newStrength > existing.dateStrength -> {
                            existing.date = date; existing.dateSource = dateSource
                        }
                        date == existing.date -> Unit // 同值保留更强来源标记
                        newStrength == existing.dateStrength -> dateConflict = true
                    }
                }
                if (existing.ean69.isBlank()) existing.ean69 = ean
                if (existing.model.isBlank()) existing.model = model
                existing.pending = listOf(pending, if (dateConflict) "日期重扫不一致" else "")
                    .filter { it.isNotBlank() }.joinToString(",")
            }
        }
        rebuildBoardList()
        val incomplete = boardRows.count { it.material.isBlank() }
        val weakDates = boardRows.count { it.dateWeak }
        tvStatus.text = "✅ 整板扫回 ${rows.size} 台（新增 $added 台，共 ${boardRows.size} 台）" +
            (if (incomplete > 0) "\n⚠️ $incomplete 台物料待确认，点行修正或靠近再扫一遍整板" else "") +
            (if (weakDates > 0) "\n🟨 $weakDates 台日期是共识/一票弱证据（黄卡），保存前会弹确认，靠近再扫可坐实" else "") +
            "\n保存时按台入库（同物料+日期分组计数量）"
        updateSaveButton()
    }
    private val codeCandidates = mutableListOf<String>()
    /** 候选值的来源（条码 / OCR），仅用于界面标注。 */
    private val codeCandidateSources = mutableMapOf<String, String>()
    private val lookup69Lazy = lazy { Barcode69Lookup(this) }
    private fun lookup69(): Barcode69Lookup = lookup69Lazy.value

    private var scanTargetField: EditText? = null
    private var scanAppendToSn = false
    private var pendingPhotoUri: Uri? = null
    private var photoFile: File? = null

    /**
     * 取图入口：统一走 camera.ImageIn。
     *
     * 三种取图方式（拍照 / 文档扫描 / 相册）共用同一份实现与参数 ——
     * 用户在采集/拆分/测试各处看到过"同一个功能、参数却不一致"的问题。
     */
    // ⚠️ 必须在这里（Activity 构造阶段）就创建，**不能用 by lazy**：
    // registerForActivityResult 要求在当前状态仍为 CREATED 时注册，
    // 延迟到点击按钮时才初始化会抛异常，表现为"相机入口点不进去"。
    private val imageIn = com.anglesgirl.labelscanner.camera.ImageIn(
        this,
        com.anglesgirl.labelscanner.camera.CameraCaptureMode.INBOUND_LABEL,
    ) { uri -> recognizeStatic(uri) }

    /** 字段补扫：实时扫码相机 → 确认框 → 填目标框（不拍照，自动识别） */
    private val liveScan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val codes = data?.getStringArrayListExtra(LiveScanActivity.EXTRA_RESULT_CODES)
                ?: data?.getStringExtra(LiveScanActivity.EXTRA_RESULT_CODE)?.let { arrayListOf(it) }
                ?: arrayListOf()
            codes.forEach { raw ->
                if (scanAppendToSn) {
                    // 「添加序列号」批量：逗号/分号/空白分隔的整串，拆成多个独立 SN。
                    // 用户 2026-09-18 实测：标签纸上多个序列号被解成一个"带逗号的集成码"，
                    // 整串当一个 SN 是错误的 —— 每个逗号分隔段都应作为独立序列号入库。
                    val parts = raw.split(Regex("[,，;；\\s]+"))
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                    if (parts.size > 1) {
                        var added = 0
                        parts.forEach { p ->
                            if (p !in snList) { snList.add(p); added++ }
                        }
                        rebuildSnList()
                        tvStatus.text = "✅ 已拆分 ${parts.size} 个序列号（新增 $added 个）"
                    } else {
                        onScannedCode(raw)
                    }
                } else {
                    onScannedCode(raw)
                }
            }
        }
    }

    private fun onScannedCode(code: String) {
        if (scanAppendToSn) {
            if (code !in snList) {
                snList.add(code)
                rebuildSnList()
                tvStatus.text = "✅ 已加入序列号: $code"
            } else {
                tvStatus.text = "⚠️ 序列号已存在: $code"
            }
        } else {
            scanTargetField?.setText(code)
            tvStatus.text = "✅ 已填入: $code（可手动修改）"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        setContentView(R.layout.activity_single_inbound)

        etMaterial = findViewById(R.id.etMaterial)
        etTrayCode = findViewById(R.id.etTrayCode)
        etDate = findViewById(R.id.etDate)
        etSn = findViewById(R.id.etSn)
        findViewById<Button>(R.id.btnToggle69).setOnClickListener { toggleMaterialEanView() }
        llSnList = findViewById(R.id.llSnList)
        llBoardList = findViewById(R.id.llBoardList)
        llCodeCandidates = findViewById(R.id.llCodeCandidates)
        tvStatus = findViewById(R.id.tvStatus)
        tvTrayCount = findViewById(R.id.tvTrayCount)
        LastSavedHint.bind(this, findViewById(R.id.tvLastSavedSn), prefix = "")
        updateTrayCount()

        findViewById<Button>(R.id.btnTakePhoto).setOnClickListener { imageIn.takePhoto() }
        findViewById<Button>(R.id.btnScanDoc).setOnClickListener { imageIn.scanDocument() }
        findViewById<Button>(R.id.btnPickGallery).setOnClickListener { imageIn.pickGallery() }
        findViewById<Button>(R.id.btnAddSn).setOnClickListener { addSnFromInput() }
        findViewById<Button>(R.id.btnScanAddSn).setOnClickListener {
            scanAppendToSn = true
            liveScan.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "序列号")
                    .putExtra(LiveScanActivity.EXTRA_BULK_MODE, true)
                    .putExtra(LiveScanActivity.EXTRA_EXPECTED_COUNT, snList.size)
                    .putStringArrayListExtra(LiveScanActivity.EXTRA_INITIAL_CODES, ArrayList(snList))
                    // 补扫一律走「定格 + 点选填入」，可多选（2026-09-14 用户要求）
                    .putExtra(LiveScanActivity.EXTRA_PICK_MODE, true)
            )
        }
        findViewById<Button>(R.id.btnBoardScan).setOnClickListener {
            boardScan.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "扫整板")
                    .putExtra(LiveScanActivity.EXTRA_BOARD_SCAN, true)
            )
        }
        findViewById<Button>(R.id.btnSave).setOnClickListener { confirmSave() }
        findViewById<Button>(R.id.btnReset).setOnClickListener { resetAll() }
        findViewById<Button>(R.id.btnLookup69).setOnClickListener { manualLookup69() }

        // 托盘号：采集开始时填一次，整批沿用（保存/清空都不重置，换托盘时手动改）
        etTrayCode.setText(TrayPrefs.get(this))
        etTrayCode.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                TrayPrefs.set(this@SingleInboundActivity, s?.toString()?.trim().orEmpty())
                updateTrayGate()
                updateTrayCount()
            }
        })

        // 托盘号门禁：未填托盘号前，禁用所有扫描/识别/保存按钮，强制先录托盘
        updateTrayGate()
        updateTrayCount()

        // 合并后只有这一个框：在「69 码」视图下输入满 13 位且 69 开头 → 自动反查物料
        etMaterial.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val v = s?.toString()?.trim().orEmpty()
                if (showingEan69 && v.length == 13 && v.startsWith("69")) {
                    recognizedEan69 = v
                    doLookup69(v, auto = true)
                }
            }
        })

        // 字段补扫按钮：弹实时扫码相机 → 确认框 → 填入（不拍照后识别）
        // 第三个元素是「目标字段语义」，传给扫码页用于**按该字段的格式给候选排序**
        // （托盘号 TP+8位数字 排前、物料 10~12 位数字排前、日期 8 位数字排前…）。
        val scanMap = mapOf(
            R.id.btnScanMaterial to Triple(etMaterial, "物料编码", "material"),
            R.id.btnScanTrayCode to Triple(etTrayCode, "托盘号", "tray"),
            R.id.btnScanDate to Triple(etDate, "生产日期", "date"),
        )
        for ((btnId, triple) in scanMap) {
            val (field, label, wantField) = triple
            findViewById<Button>(btnId).setOnClickListener {
                scanAppendToSn = false
                scanTargetField = field
                liveScan.launch(
                    Intent(this, LiveScanActivity::class.java)
                        .putExtra(LiveScanActivity.EXTRA_TITLE, label)
                        .putExtra(LiveScanActivity.EXTRA_WANT_FIELD, wantField)
                        // 补扫一律走「定格 + 点选填入」：画面顶住、识别内容画框，
                        // 只填点选的，绝不一把全填（2026-09-14 用户要求）
                        .putExtra(LiveScanActivity.EXTRA_PICK_MODE, true)
                )
            }
        }

        rebuildSnList()
        rebuildBoardList()
        rebuildCodeCandidates()
        updateSaveButton()
    }

    private fun recognizeStatic(uri: Uri) {
        tvStatus.text = "识别中..."
        StaticRecognizer.recognizeUri(
            resolver = contentResolver, uri = uri, lookup69 = { ean -> lookup69().lookup(ean) },
            onResult = { result -> runOnUiThread { showResult(result) } },
            onError = { msg -> runOnUiThread { tvStatus.text = "识别失败：$msg" } }
        )
    }

    private fun showResult(result: LabelResult) {
        showingEan69 = false
        findViewById<Button>(R.id.btnToggle69).text = "69"
        etMaterial.setText(result.materialCode)
        etDate.setText(result.productionDate)
        recognizedEan69 = result.ean69
        recognizedModel = result.model
        crossCheckEan(result.ean69, result.materialCode)
        if (showingEan69 && result.ean69.isNotBlank()) etMaterial.setText(result.ean69)
        snList.clear()
        if (result.serialNumber.isNotBlank()) snList.add(result.serialNumber)
        rebuildSnList()

        codeCandidates.clear()

        codeCandidateSources.clear()

        for (b in result.barcodes) {
            val v = b.trim()
            if (v.isNotEmpty() && v !in codeCandidates) {
                codeCandidates.add(v)
                codeCandidateSources[v] = "条码"
            }
        }

        result.ocrText.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            if (line !in codeCandidates) {
                codeCandidates.add(line)
                codeCandidateSources[line] = "OCR"
            }
        }
        rebuildCodeCandidates()

        var tips = ""
        tvStatus.setTextColor(if (result.materialFromEan69) cc(R.color.ls_err) else cc(R.color.ls_primary))
        if (result.materialFromEan69) tips = "🔴 商品码提供的补码：${result.materialCode}"
        if (eanMismatchWarning.isNotBlank()) tips = (if (tips.isEmpty()) "" else "$tips\n") + eanMismatchWarning
        if (recognizedEan69.isNotBlank()) tips = (if (tips.isEmpty()) "" else "$tips\n") +
            "69码：$recognizedEan69" + if (recognizedModel.isNotBlank()) " · 型号：$recognizedModel" else ""
        if (result.materialCode.isBlank()) {
            tips = (if (tips.isEmpty()) "" else "$tips\n") + "⚠️ 未识别到物料"
            // 远程反查（Turso 库）
            if (result.ean69.isNotBlank()) {
                lookup69().lookupRemote(result.ean69) { material ->
                    runOnUiThread {
                        if (material != null && etMaterial.text.toString().isBlank()) {
                            recognizedEan69 = result.ean69
                            crossCheckEan(result.ean69, material)
                            val padded = CandidateNormalizer.normalize(material, "material")
                            etMaterial.setText(padded)
                            tvStatus.text = "🔁 69码远程反查物料: $padded（可修改）" +
                                (result.recognitionNote.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: "")
                        }
                    }
                }
            }
        } else if (result.productionDate == "19000101" && tips.isEmpty()) {
            tips = "⚠️ 未识别到生产日期"
        }
        val hasConfirmedResult = result.barcodes.isNotEmpty() || result.ocrText.isNotBlank() ||
            result.materialCode.isNotBlank() || result.productionDate.isNotBlank() ||
            result.ean69.isNotBlank() || result.serialNumber.isNotBlank()
        tvStatus.text = (if (!hasConfirmedResult) "⚠️ 未识别到稳定结果" else "✅ 识别完成 ${result.barcodes.size} 个已确认条码${if (tips.isEmpty()) "" else "，$tips"}") +
            (result.recognitionNote.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: "")
        updateSaveButton()
    }

    private fun addSnFromInput() {
        val sn = etSn.text.toString().trim()
        if (sn.isEmpty()) { Toast.makeText(this, "先在序列号框输入内容", Toast.LENGTH_SHORT).show(); return }
        if (sn in snList) { Toast.makeText(this, "序列号已存在", Toast.LENGTH_SHORT).show(); return }
        snList.add(sn)
        rebuildSnList()
        etSn.setText("")
    }

    /**
     * 切换显示：物料编码 ⟷ 69 码。
     *
     * 两者一一对应，切换时顺带用对照表把另一侧补出来 —— 这就是"互补互查"。
     */
    private fun toggleMaterialEanView() {
        val cur = etMaterial.text.toString().trim()
        val targetEan = !showingEan69
        val other: String = if (targetEan) {
            val ean = if (cur.length == 13 && cur.startsWith("69")) cur else recognizedEan69
            if (ean.isNotBlank()) {
                recognizedEan69 = ean
                ean
            } else {
                lookup69().lookupEntryByMaterial(
                    if (cur.length == 10) cur + "01" else cur
                )?.also { recognizedEan69 = it.first; if (recognizedModel.isBlank()) recognizedModel = it.second.model }?.first
                    ?: lookup69().lookupByMaterial(cur)?.also { recognizedEan69 = it } ?: cur
            }
        } else {
            val ean = if (cur.length == 13 && cur.startsWith("69")) cur else recognizedEan69
            if (ean.isNotBlank()) {
                recognizedEan69 = ean
                crossCheckEan(ean, "")
                lookup69().lookup(ean) ?: cur
            } else cur
        }
        // 查不到另一侧就不翻转状态：否则框里是物料、状态说是 69 视图，保存被误拦/误学。
        val otherOk = if (targetEan) Regex("^69\\d{11}$").matches(other)
                      else other.isNotBlank() && !Regex("^69\\d{11}$").matches(other)
        if (!otherOk) {
            Toast.makeText(this, "对照表里没有这一项，请手工填写", Toast.LENGTH_SHORT).show()
            return
        }
        showingEan69 = targetEan
        findViewById<Button>(R.id.btnToggle69).text = if (showingEan69) "物料" else "69"
        etMaterial.setText(if (showingEan69) other else CandidateNormalizer.normalize(other, "material"))
        Toast.makeText(
            this,
            if (showingEan69) "已切换为 69 码" else "已切换为物料编码",
            Toast.LENGTH_SHORT,
        ).show()
    }

    /** 手动点「🔁 查」：无论物料是否已填都强制反查 */
    private fun manualLookup69() {
        val ean = currentEan69
        if (ean.isEmpty()) {
            Toast.makeText(this, "先输入/扫描 69 商品码", Toast.LENGTH_SHORT).show()
            return
        }
        doLookup69(ean, auto = false)
    }

    /**
     * 69 码反查物料：本地表 → 远程 Turso 库。
     * auto=true 时静默（自动触发），失败不弹提示；手动查会明确报告结果。
     */
    private fun doLookup69(ean: String, auto: Boolean) {
        // 1. 本地表命中直接填
        val local = lookup69().lookup(ean)
        if (local != null) {
            val padded = CandidateNormalizer.normalize(local, "material")
            val cur = etMaterial.text.toString().trim()
            val curMaterial = if (cur.length == 13 && cur.startsWith("69")) "" else cur
            val warn = crossCheckEan(ean, curMaterial)
            if (warn.isNotBlank()) {
                tvStatus.text = warn
                return
            }
            showingEan69 = false
            findViewById<Button>(R.id.btnToggle69).text = "69"
            etMaterial.setText(padded)
            tvStatus.text = "🔁 本地反查命中：$ean → $padded" +
                if (recognizedModel.isNotBlank()) " · 型号：$recognizedModel" else ""
            return
        }
        // 2. 未配置远程库
        val url = SettingsActivity.getUrl(this)
        val token = SettingsActivity.getToken(this)
        if (url.isEmpty() || token.isEmpty()) {
            if (!auto) {
                tvStatus.text = "⚠️ 未配置反查数据库，请到 ⚙️ 设置 填写连接地址和 Token"
                Toast.makeText(this, "请先在设置里配置反查数据库", Toast.LENGTH_LONG).show()
            }
            return
        }
        // 3. 远程查
        tvStatus.text = "🔁 反查中：$ean ..."
        lookup69().lookupRemote(ean) { material ->
            runOnUiThread {
                if (material != null) {
                    val padded = CandidateNormalizer.normalize(material, "material")
                    etMaterial.setText(padded)
                    tvStatus.text = "✅ 反查成功：$ean → $padded（已缓存本地）"
                } else {
                    tvStatus.text = "❌ 数据库中无此 69 码：$ean（可手动填物料，保存后自动学习）"
                    if (!auto) Toast.makeText(this, "库中无此 69 码", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun rebuildSnList() {
        llSnList.removeAllViews()
        for ((index, sn) in snList.withIndex()) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_sn_row, llSnList, false)
            val tvSn = row.findViewById<TextView>(R.id.tvSnItem)
            // 易混淆字符（O/0、I/l/1）标红加粗：OCR 分不清这些形状，人眼同样分不清，
            // 标出来才能让人专注于核对这些位（用户明确要求）。
            // SN 也按来源判断：只有 OCR 途径得到的才可能认错字符、才需要标红核对
            val snFromOcr = codeCandidateSources[sn]?.contains("OCR") == true
            tvSn.text = android.text.TextUtils.concat(
                "${index + 1}. ",
                if (snFromOcr) AmbiguousChar.highlight(sn) else sn,
            )
            tvSn.setOnClickListener { editSn(index) }
            row.findViewById<Button>(R.id.btnDelSn).setOnClickListener {
                if (index in snList.indices) snList.removeAt(index)
                rebuildSnList()
            }
            llSnList.addView(row)
        }
        updateSaveButton()
    }

    /**
     * 人工修正某个序列号。
     *
     * OCR 对形状相同的字符（O/0、I/l/1）几乎无法分辨；没有条码这类权威来源时
     * 自动纠正不可靠，所以把判断交给用户：红色标注指出可疑位，点一下就能改。
     */
    private fun editSn(index: Int) {
        val old = snList.getOrNull(index) ?: return
        val input = EditText(this).apply {
            setText(old)
            setSelection(old.length)
            hint = AmbiguousChar.hint(old) ?: "修改序列号"
        }
        AlertDialog.Builder(this)
            .setTitle("修正序列号")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val nv = input.text.toString().trim()
                if (nv.isNotEmpty()) {
                    snList[index] = nv
                    rebuildSnList()
                    Toast.makeText(this, "已修正", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun rebuildCodeCandidates() {
        llCodeCandidates.removeAllViews()
        if (codeCandidates.isEmpty()) {
            llCodeCandidates.visibility = android.view.View.GONE
            return
        }
        llCodeCandidates.visibility = android.view.View.VISIBLE
        for (code in codeCandidates) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_sn_row, llCodeCandidates, false)
            val tv = row.findViewById<TextView>(R.id.tvSnItem)
            val src = codeCandidateSources[code]
            tv.text = if (src == null) code
            else android.text.TextUtils.concat("[$src] ", code)
            tv.setTextColor(
                if (src?.contains("OCR") == true) cc(R.color.ls_neutral) else cc(R.color.ls_primary)
            )
            row.findViewById<Button>(R.id.btnDelSn).text = "选"
            row.findViewById<Button>(R.id.btnDelSn).setOnClickListener { showCodeActionDialog(code) }
            row.setOnClickListener { showCodeActionDialog(code) }
            llCodeCandidates.addView(row)
        }
    }

    /** 条码用途选择：手动加入前统一走 CandidateNormalizer（整理 + 校验 + 修改提示，
     *  2026-09-15：OCR 隔开/前缀粘连的值不该原样贴进字段）。 */
    private fun showCodeActionDialog(code: String) {
        AlertDialog.Builder(this)
            .setTitle("条码: $code")
            .setItems(arrayOf(
                "🏷️ 设为物料编码", "📦 设为托盘号", "📅 设为生产日期",
                "🔢 设为 69 商品码",
                "➕ 加入序列号列表", "❌ 取消"
            )) { _, which ->
                when (which) {
                    0 -> CandidateNormalizer.applyWithCheck(this, code, "material") { v ->
                        etMaterial.setText(v); Toast.makeText(this, "物料已设为 $v", Toast.LENGTH_SHORT).show()
                    }
                    1 -> CandidateNormalizer.applyWithCheck(this, code, "tray") { v ->
                        etTrayCode.setText(v); Toast.makeText(this, "托盘号已设为 $v", Toast.LENGTH_SHORT).show()
                    }
                    2 -> CandidateNormalizer.applyWithCheck(this, code, "date") { v ->
                        etDate.setText(v); Toast.makeText(this, "日期已设为 $v", Toast.LENGTH_SHORT).show()
                    }
                    3 -> CandidateNormalizer.applyWithCheck(this, code, "ean69") { v ->
                        recognizedEan69 = v
                        val cur = etMaterial.text.toString().trim()
                        val curMaterial = if (cur.length == 13 && cur.startsWith("69")) "" else cur
                        val warn = crossCheckEan(v, curMaterial)
                        val m = lookup69().lookup(v)
                        when {
                            warn.isNotBlank() -> tvStatus.text = warn
                            m != null -> { showingEan69 = false; etMaterial.setText(m) }
                            else -> { showingEan69 = true; etMaterial.setText(v) }
                        }
                        Toast.makeText(this, "69 码已设为 $v", Toast.LENGTH_SHORT).show()
                    }
                    4 -> {
                        val v = CandidateNormalizer.normalize(code, "sn")
                        val err = CandidateNormalizer.validate(v, "sn")
                        if (err != null) {
                            CandidateNormalizer.applyWithCheck(this, code, "sn") { fixed ->
                                addSn(fixed)
                            }
                        } else {
                            addSn(v)
                        }
                    }
                }
            }
            .show()
    }

    /** 加入 SN 列表（去重 + 提示）。 */
    private fun addSn(v: String) {
        if (v !in snList) {
            snList.add(v)
            rebuildSnList()
            Toast.makeText(this, "已加入序列号: $v", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "序列号已存在", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmSave() {
        if (boardRows.isNotEmpty()) { saveBoardRows(); return }
        if (etSn.text.toString().isNotBlank() && etSn.text.toString().trim() !in snList && snList.isNotEmpty()) {
            snList.add(etSn.text.toString().trim())
        }
        if (snList.isEmpty()) {
            val single = etSn.text.toString().trim()
            if (single.isEmpty()) { Toast.makeText(this, "序列号不能为空", Toast.LENGTH_SHORT).show(); return }
            snList.add(single)
        }
        var material = etMaterial.text.toString().trim()
        if (material.isEmpty()) { Toast.makeText(this, "物料编码为空（识别不到请扫码或手输）", Toast.LENGTH_SHORT).show(); return }
        // 69 视图下框里是 69 码不是物料：保存前反查真物料，查不到拦截，
        // 绝不把 69 码存进物料列、更不能 learn(69,69) 污染对照表。
        if (showingEan69 || Regex("^69\\d{11}$").matches(material)) {
            val eanInBox = material
            val hit = lookup69().lookup(eanInBox)
            if (hit.isNullOrBlank()) {
                Toast.makeText(this, "框里是 69 码且对照表无对应物料，请切回物料视图填写物料编码", Toast.LENGTH_LONG).show()
                return
            }
            recognizedEan69 = eanInBox
            material = CandidateNormalizer.normalize(hit, "material")
            showingEan69 = false
            findViewById<Button>(R.id.btnToggle69).text = "69"
            etMaterial.setText(material)
        }

        val tray = etTrayCode.text.toString().trim()
        if (tray.isEmpty()) { Toast.makeText(this, "托盘号必填（扫描或输入托盘码）", Toast.LENGTH_SHORT).show(); return }
        val date = etDate.text.toString().trim()
        val ean = currentEan69
        // 保存前按当前框值重比对：人工改对了物料，旧警告自动解除
        crossCheckEan(ean, if (material.length == 13 && material.startsWith("69")) "" else material)

        // 重码防护：同 SN 只保留一条（2026-09-15 用户反馈保存有重码会崩溃）
        val uniq = snList.distinct()
        val records = uniq.map { sn ->
            LabelResult(
                materialCode = material, productionDate = date, serialNumber = sn,
                // 数量 = 本次序列号个数（与单箱页同一套规则）：
                // WMS 会校验"数量与 SN 是否一致"，不一致就直接拒绝导入。
                quantity = uniq.size,
                ean69 = ean, model = recognizedModel,
                trayCode = tray, barcodes = codeCandidates.toList()
            )
        }
        // 增量追加（按 SN upsert）+ 后台执行：扫描保存不再全量替换，数据多也不卡
        DbExecutor.run({
            RecordStore.append(this@SingleInboundActivity, records)
            // 同批同物料只 learn 一次，不逐条重复写
            // 不一致警告未解除时不 learn，避免把可能误识别的物料写进对照表污染主数据
            if (eanMismatchWarning.isBlank()) {
                records.distinctBy { it.ean69 to it.materialCode }
                    .forEach { lookup69().learn(it.ean69, it.materialCode, it.model) }
            }
            records.size
        }) { result ->
            result.onSuccess { saved ->
                LastSavedHint.refresh(this@SingleInboundActivity, findViewById(R.id.tvLastSavedSn), prefix = "")
                updateTrayCount()
                tvStatus.text = "✅ 已保存 $saved 条（物料 $material，托盘 $tray）" +
                    if (snList.size > uniq.size) "（自动去重 ${snList.size - uniq.size} 个重复序列号）" else ""
                Toast.makeText(this@SingleInboundActivity, "已保存 $saved 条", Toast.LENGTH_SHORT).show()
                resetAll()
            }.onFailure {
                Toast.makeText(this@SingleInboundActivity, "保存失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun resetAll() {
        // 托盘号保留（整批沿用），其余清空
        etMaterial.setText(""); etDate.setText("")
        etSn.setText(""); recognizedEan69 = ""; recognizedModel = ""; eanMismatchWarning = ""
        showingEan69 = false; findViewById<Button>(R.id.btnToggle69).text = "69"
        snList.clear(); codeCandidates.clear(); boardRows.clear()
        rebuildSnList(); rebuildCodeCandidates(); rebuildBoardList()
        tvStatus.text = ""
    }

    private fun updateSaveButton() {
        findViewById<Button>(R.id.btnSave).text = when {
            boardRows.isNotEmpty() -> "✅ 保存整板（${boardRows.size} 台，每台独立）"
            snList.size <= 1 -> "✅ 保存入库（每 SN 一行）"
            else -> "✅ 保存入库（${snList.size} 条，共享字段）"
        }
    }

    /**
     * 整板台列表（vc62 列表式界面）：每台一张卡片，SN/物料/日期/型号/69 全显示，
     * 待确认整卡红底+红字，点卡修正、✕ 删除。标题行带统计（台数/已齐/待确认/
     * 不同物料·日期种数），一眼看清这板混了多少种。共享字段模式在下方保留兼容。
     */
    private fun rebuildBoardList() {
        val title = findViewById<TextView>(R.id.tvBoardTitle)
        val pendingCount = boardRows.count {
            it.material.isBlank() || it.date.isBlank() || it.pending.isNotBlank()
        }
        title.text = if (boardRows.isEmpty()) "整板采集列表（暂无，点上方扫整板）" else
            "整板采集列表：共 ${boardRows.size} 台 · 已齐 ${boardRows.size - pendingCount} 台" +
            " · 待确认 $pendingCount 台" +
            " · 物料 ${boardRows.map { it.material }.filter { it.isNotBlank() }.distinct().size} 种" +
            " · 日期 ${boardRows.map { it.date }.filter { it.isNotBlank() }.distinct().size} 种" +
            (if (boardRows.any { it.dateWeak }) " · 🟨日期待核 ${boardRows.count { it.dateWeak }} 台" else "") +
            "（点卡可修正）"
        title.setTextColor(cc(if (pendingCount > 0) R.color.ls_err else R.color.ls_text_dim))
        llBoardList.visibility = if (boardRows.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        llBoardList.removeAllViews()
        for ((index, row) in boardRows.withIndex()) {
            val view = LayoutInflater.from(this).inflate(R.layout.item_board_row, llBoardList, false)
            val isPending = row.material.isBlank() || row.date.isBlank() || row.pending.isNotBlank()
            // 红=待确认不能直接存；黄=日期弱证据（共识/一票）可存但保存前弹确认。
            if (isPending) view.setBackgroundColor(cc(R.color.ls_err_bg))
            else if (row.dateWeak) view.setBackgroundColor(cc(R.color.ls_warn_bg))
            view.findViewById<TextView>(R.id.tvBoardSn).text = "${index + 1}. ${row.sn}"
            view.findViewById<TextView>(R.id.tvBoardFields).text =
                "物料 ${row.material.ifBlank { "待确认" }} · 日期 " +
                (if (row.date.isBlank()) "待确认"
                 else row.date + when (row.dateSource) {
                     "board" -> "（整板共识·待核）"
                     "single" -> "（一票·待核）"
                     else -> ""
                 }) +
                "\n型号 ${row.model.ifBlank { "—" }} · 69码 ${row.ean69.ifBlank { "—" }}"
            val tvPending = view.findViewById<TextView>(R.id.tvBoardPending)
            if (isPending) {
                tvPending.visibility = android.view.View.VISIBLE
                val reasons = mutableListOf<String>()
                if (row.material.isBlank()) reasons += "物料待确认"
                if (row.date.isBlank()) reasons += "日期待确认"
                if (row.pending.contains("69不一致")) reasons += "69与物料不一致"
                if (row.pending.contains("日期重扫不一致")) reasons += "日期重扫不一致"
                tvPending.text = "⚠️ " + reasons.joinToString(" · ") + "，点卡修正"
            } else if (row.dateWeak) {
                tvPending.visibility = android.view.View.VISIBLE
                tvPending.setTextColor(cc(R.color.ls_warn))
                tvPending.text = "🟨 日期" +
                    (if (row.dateSource == "board") "整板共识补的、非本台实测" else "只测到一票") +
                    "，保存前请核对（靠近再扫可坐实）"
            }
            view.setOnClickListener { editBoardRow(index) }
            view.findViewById<Button>(R.id.btnDelBoard).setOnClickListener {
                if (index in boardRows.indices) boardRows.removeAt(index)
                rebuildBoardList(); updateSaveButton()
            }
            llBoardList.addView(view)
        }
    }

    /** 修正一台的物料/日期/型号/69（整板关联不确定时人工定，不拿别台的值顶）。 */
    private fun editBoardRow(index: Int) {
        val row = boardRows.getOrNull(index) ?: return
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val etMat = EditText(this).apply { hint = "物料编码"; setText(row.material) }
        val etDt = EditText(this).apply { hint = "生产日期 yyyyMMdd"; setText(row.date) }
        val etModel = EditText(this).apply { hint = "型号（可选）"; setText(row.model) }
        val etEan = EditText(this).apply { hint = "69 码（可选）"; setText(row.ean69) }
        box.addView(etMat); box.addView(etDt); box.addView(etModel); box.addView(etEan)
        AlertDialog.Builder(this)
            .setTitle("修正 ${row.sn}")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                row.material = CandidateNormalizer.normalize(etMat.text.toString().trim(), "material")
                row.date = etDt.text.toString().trim(); row.dateSource = "" // 人工定 = 强证据
                row.model = etModel.text.toString().trim()
                row.ean69 = etEan.text.toString().trim()
                // 69 互查：物料空则反查补，型号空则补型号，不一致标待确认不覆盖。
                var mismatch = false
                if (row.ean69.isNotBlank()) {
                    lookup69().lookupEntry(row.ean69)?.let { entry ->
                        val mNorm = if (entry.materialCode.length == 10)
                            entry.materialCode + "01" else entry.materialCode
                        if (row.material.isBlank()) row.material = mNorm
                        else if (row.material != mNorm) mismatch = true
                        if (row.model.isBlank()) row.model = entry.model
                    }
                }
                val tokens = mutableListOf<String>()
                if (row.material.isBlank()) tokens += "material"
                if (row.date.isBlank()) tokens += "date"
                if (mismatch) tokens += "69不一致"
                row.pending = tokens.joinToString(",")
                rebuildBoardList(); updateSaveButton()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 整板保存：每台一条记录，数量按（物料+日期+69+型号）分组计
     * （与共享字段保存同一口径：WMS 校验数量与 SN 数一致）。
     * 物料缺失的台不存、留在列表待补，绝不拿别台物料顶替。
     */
    private fun saveBoardRows() {
        val tray = etTrayCode.text.toString().trim()
        if (tray.isEmpty()) { Toast.makeText(this, "托盘号必填（扫描或输入托盘码）", Toast.LENGTH_SHORT).show(); return }
        // 日期重扫不一致的台不存（同强度两日期分不清），留在列表点卡人工定。
        val ready = boardRows.filter {
            it.material.isNotBlank() && !it.pending.contains("日期重扫不一致")
        }
        if (ready.isEmpty()) {
            Toast.makeText(this, "整板台都待确认，先点行修正或再扫一遍", Toast.LENGTH_LONG).show(); return
        }
        // 弱证据日期（共识传播/一票定）保存前弹确认逐台列 SN+日期+来源；
        // 取消则整批不保存、列表原样保留（最稳妥，不做部分保存免得
        // 数量分组口径对不上），确认才按原逻辑整批存。
        val weak = ready.filter { it.dateWeak }
        if (weak.isNotEmpty()) {
            val lines = weak.joinToString("\n") { row ->
                "${row.sn}  日期 ${row.date}（${if (row.dateSource == "board") "整板共识" else "一票定"}）"
            }
            AlertDialog.Builder(this)
                .setTitle("🟨 ${weak.size} 台日期待核，确认保存？")
                .setMessage("以下日期不是本台多票实测，可能误填，请核对：\n\n$lines" +
                    "\n\n取消则整批不保存，可靠近标签再扫一遍坐实，或点黄卡人工改。")
                .setPositiveButton("确认无误，保存") { _, _ -> persistBoardRows(ready, tray) }
                .setNegativeButton("取消，不保存", null)
                .show()
            return
        }
        persistBoardRows(ready, tray)
    }

    private fun persistBoardRows(ready: List<BoardRow>, tray: String) {
        val groups = ready.groupBy { listOf(it.material, it.date, it.ean69, it.model) }
        val records = ready.map { row ->
            LabelResult(
                materialCode = row.material, productionDate = row.date, serialNumber = row.sn,
                quantity = groups[listOf(row.material, row.date, row.ean69, row.model)]?.size ?: 1,
                ean69 = row.ean69, model = row.model, trayCode = tray,
                recognitionNote = if (row.dateWeak)
                    "日期来源：${if (row.dateSource == "board") "整板共识" else "一票定"}，用户保存前已确认"
                else "",
            )
        }
        DbExecutor.run({
            RecordStore.append(this@SingleInboundActivity, records)
            // 69 与物料不一致的台不 learn，防把错配写进对照表（与共享路径同规则）。
            ready.filter { !it.pending.contains("69不一致") }
                .distinctBy { it.ean69 to it.material }
                .forEach { lookup69().learn(it.ean69, it.material, it.model) }
            records.size
        }) { result ->
            result.onSuccess { saved ->
                LastSavedHint.refresh(this@SingleInboundActivity, findViewById(R.id.tvLastSavedSn), prefix = "")
                updateTrayCount()
                val left = boardRows.size - ready.size
                boardRows.removeAll(ready.toSet())
                rebuildBoardList(); updateSaveButton()
                tvStatus.text = "✅ 整板已保存 $saved 台（托盘 $tray）" +
                    (if (left > 0) "\n⚠️ $left 台待确认未保存，留在列表里补" else "")
                Toast.makeText(this@SingleInboundActivity, "已保存 $saved 台", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(this@SingleInboundActivity, "保存失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateTrayCount() {
        if (!::tvTrayCount.isInitialized || !::etTrayCode.isInitialized) return
        val tray = etTrayCode.text.toString().trim()
        if (tray.isEmpty()) {
            tvTrayCount.text = "当前托盘已保存：已存箱数 0 条 · 已存 SN 数 0 个"
            return
        }
        // SQL COUNT 走 tray_code 索引，毫秒级；不用全量加载该托盘再取 size。
        // 箱数按箱号去重计（每 SN 一行，一箱多 SN 时记录条数等于 SN 数，不能当箱数）。
        val boxCount = RecordStore.countDistinctBoxesByTrayCode(this, tray)
        val snCount = RecordStore.countSerialNumbersByTrayCode(this, tray)
        tvTrayCount.text = "当前托盘已保存：已存箱数 $boxCount 条 · 已存 SN 数 $snCount 个"
    }

    /**
     * 托盘号门禁：托盘号为空前，禁用所有扫描/识别/保存动作。
     */
    private fun updateTrayGate() {
        val hasTray = etTrayCode.text.toString().trim().isNotEmpty()
        val locked = !hasTray
        val gated = listOf(
            R.id.btnTakePhoto, R.id.btnScanDoc, R.id.btnPickGallery, R.id.btnBoardScan,
            R.id.btnScanMaterial, R.id.btnToggle69,
            R.id.btnLookup69, R.id.btnScanDate,
            R.id.btnScanAddSn, R.id.btnSave,
        )
        for (id in gated) findViewById<Button>(id).isEnabled = !locked
        tvStatus.text = if (locked) "⚠️ 请先填写托盘号（必填），才能扫描入库" else ""
    }

    /** 取主题色（跟随深浅模式）。 */
    private fun cc(resId: Int): Int = androidx.core.content.ContextCompat.getColor(this, resId)
}
