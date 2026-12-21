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
import com.anglesgirl.labelscanner.camera.LiveSampleEvidence
import com.anglesgirl.labelscanner.data.Barcode69Lookup
import com.anglesgirl.labelscanner.data.DbExecutor
import com.anglesgirl.labelscanner.data.RecordStore
import com.anglesgirl.labelscanner.model.BoxParser
import com.anglesgirl.labelscanner.model.LabelResult
import com.anglesgirl.labelscanner.util.AmbiguousChar
import com.anglesgirl.labelscanner.util.LastSavedHint
import com.anglesgirl.labelscanner.util.TrayPrefs
import java.io.File

/**
 * 📦 单箱入库：一个外箱（LPN）对应多个序列号。
 *
 * 流程：相册选标签图 → 自动识别（物料=SAP号 / LPN=CA开头 / 日期 / 型号 / 全部 SN）
 * → 人工确认/增删 SN → 保存（每 SN 展开为一条记录，共享物料/箱号/日期）。
 */
class SingleBoxInboundActivity : AppCompatActivity() {

    private lateinit var etMaterial: EditText
    /** 二中心编码（印的 SAP）：只在双码标签上有值，单码标签隐藏整行。 */
    private lateinit var etSecondMaterial: EditText
    private lateinit var llSecondMaterial: LinearLayout
    private lateinit var etBox: EditText
    private lateinit var etDate: EditText
    private lateinit var etManualSn: EditText
    private lateinit var etTrayCode: EditText
    private lateinit var llSnList: LinearLayout
    private lateinit var llCodeCandidates: LinearLayout
    private lateinit var tvBoxStatus: TextView
    private lateinit var tvTrayCount: TextView

    private val snList = mutableListOf<String>()

    /**
     * 哪些 SN 来自「OCR 兜底」—— 即条码完全没扫出东西、只能靠 OCR 认出来的时候。
     *
     * 这类值可靠性明显偏低（OCR 连 O/0 都分不清），所以列表里标出「⚠️OCR推定」
     * 提醒必须人工核对。用户点进去改过之后就把标记去掉 —— 说明他已经核对过了。
     */
    private val snFromOcr = mutableSetOf<String>()
    private val codeCandidates = mutableListOf<String>()
    /** 候选值的来源（条码 / OCR），仅用于界面标注。 */
    private val codeCandidateSources = mutableMapOf<String, String>()
    private val lookup69Lazy = lazy { Barcode69Lookup(this) }
    private fun lookup69(): Barcode69Lookup = lookup69Lazy.value

    /** 字段补扫目标字段引用 */
    private var scanTargetField: EditText? = null
    /** 补扫结果加入 SN 列表（而非填单个字段） */
    private var scanAppendToSn = false
    private var materialFromEan69 = false
    private var recognizedEan69 = ""
    private var recognizedModel = ""
    private var eanMismatchWarning = ""

    /**
     * 物料输入框当前显示的是 69 码还是物料编码。
     * 两者一一对应，UI 上合并为一个字段 + 按钮切换，不再占两行。
     */
    private var showingEan69 = false
    /** 最近已知的 69 码（条码扫到的或由物料反查得到的）。 */
    private var lastKnownEan69 = ""
    /** 最近已知的物料编码。 */
    private var lastKnownMaterial = ""

    private var pendingPhotoUri: Uri? = null
    private var photoFile: File? = null

    /** 字段补扫：实时扫码相机 → 确认框 → 填目标框（不拍照，自动识别） */
    private val liveScan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val codes = data?.getStringArrayListExtra(LiveScanActivity.EXTRA_RESULT_CODES)
                ?: data?.getStringExtra(LiveScanActivity.EXTRA_RESULT_CODE)?.let { arrayListOf(it) }
                ?: arrayListOf()
            codes.forEach(::onScannedCode)
        }
    }

    /** 整箱直播：相机累计扫完整箱（SN 够 QTY 自动回），直接填字段 + 换整批 SN。 */
    private val boxScan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val sns = data.getStringArrayListExtra(LiveScanActivity.EXTRA_RESULT_CODES).orEmpty()
        val boxCode = data.getStringExtra(LiveScanActivity.EXTRA_BOX_CODE).orEmpty()
        val material = data.getStringExtra(LiveScanActivity.EXTRA_BOX_MATERIAL).orEmpty()
        val secondMaterial = data.getStringExtra(LiveScanActivity.EXTRA_BOX_SECOND_MATERIAL).orEmpty()
        val date = data.getStringExtra(LiveScanActivity.EXTRA_BOX_DATE).orEmpty()
        val qty = data.getIntExtra(LiveScanActivity.EXTRA_BOX_QTY, 0)
        val ean69 = data.getStringExtra(LiveScanActivity.EXTRA_BOX_EAN69).orEmpty()
        val model = data.getStringExtra(LiveScanActivity.EXTRA_BOX_MODEL).orEmpty()
        // 新箱先清上一箱全部残留（69/型号/警告/视图/候选），字段无条件赋值：
        // 否则 B 箱会挂上 A 箱的 69/型号，保存 learn 把 A 的映射改成 B 的物料。
        recognizedEan69 = ""; recognizedModel = model; eanMismatchWarning = ""
        lastKnownEan69 = ""; lastKnownMaterial = ""; materialFromEan69 = false
        showingEan69 = false; findViewById<Button>(R.id.btnToggle69).text = "69"
        codeCandidates.clear(); codeCandidateSources.clear(); rebuildCodeCandidates()
        etMaterial.setText(material)
        etSecondMaterial.setText(secondMaterial)
        llSecondMaterial.visibility =
            if (secondMaterial.isNotBlank()) android.view.View.VISIBLE else android.view.View.GONE
        etBox.setText(boxCode)
        etDate.setText(date)
        // 带回的 69/型号与物料互查：补另一侧、不一致警告（警告时保存不 learn）。
        crossFillMaterialEan(material, ean69)
        if (material.isBlank() && lastKnownMaterial.isNotBlank()) {
            etMaterial.setText(lastKnownMaterial); materialFromEan69 = true
        }
        // 整箱扫描返回的是这一箱的完整 SN 集，直接替换（旧 SN 属于上一箱，混着会错）。
        snList.clear()
        snFromOcr.clear()
        snList.addAll(sns)
        rebuildSnList()
        val qtyPart = if (qty > 0) "（目标 $qty）" else ""
        // 没扫满别说"扫完"（2026-12-19 真机 5/10 就手动回了）：明说还差几个。
        val head = if (qty > 0 && sns.size < qty)
            "⚠️ 整箱未扫满：${sns.size} 个序列号$qtyPart，还差 ${qty - sns.size} 个，可再扫整箱或逐个补扫"
        else "✅ 整箱扫完：${sns.size} 个序列号$qtyPart"
        tvBoxStatus.text = head +
            (if (boxCode.isNotBlank()) "，箱号 $boxCode" else "，箱号未识别") +
            (if (recognizedEan69.isNotBlank()) "\n69码：$recognizedEan69" +
                if (recognizedModel.isNotBlank()) " · 型号：$recognizedModel" else "" else "") +
            (if (eanMismatchWarning.isNotBlank()) "\n$eanMismatchWarning" else "")
    }

    private fun onScannedCode(code: String) {
        if (scanAppendToSn) {
            if (code !in snList) {
                snList.add(code)
                rebuildSnList()
                tvBoxStatus.text = "✅ 已加入序列号: $code"
            } else {
                tvBoxStatus.text = "⚠️ 序列号已存在: $code"
            }
        } else {
            scanTargetField?.setText(code)
            tvBoxStatus.text = "✅ 已填入: $code（可手动修改）"
        }
    }

    /**
     * 取图入口：统一走 camera.ImageIn。
     *
     * 三种取图方式（拍照 / 文档扫描 / 相册）共用同一份实现与参数。
     */
    // ⚠️ 必须在这里（Activity 构造阶段）就创建，**不能用 by lazy**。
    private val imageIn = com.anglesgirl.labelscanner.camera.ImageIn(
        this,
        com.anglesgirl.labelscanner.camera.CameraCaptureMode.INBOUND_LABEL,
    ) { uri -> recognizeLabel(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge：状态栏/导航栏不留黑色遮罩
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        setContentView(R.layout.activity_single_box)

        etMaterial = findViewById(R.id.etMaterial)
        etSecondMaterial = findViewById(R.id.etSecondMaterial)
        llSecondMaterial = findViewById(R.id.llSecondMaterial)
        // 物料编码 ⟷ 69 码 一一对应：同一个输入框，按钮切换显示
        findViewById<Button>(R.id.btnToggle69).setOnClickListener { toggleMaterialEanView() }
        etBox = findViewById(R.id.etBox)
        etDate = findViewById(R.id.etDate)
        etManualSn = findViewById(R.id.etManualSn)
        etTrayCode = findViewById(R.id.etTrayCode)
        llSnList = findViewById(R.id.llSnList)
        llCodeCandidates = findViewById(R.id.llCodeCandidates)
        tvBoxStatus = findViewById(R.id.tvBoxStatus)
        tvTrayCount = findViewById(R.id.tvTrayCount)
        LastSavedHint.bind(this, findViewById(R.id.tvLastSavedSn))
        updateTrayCount()

        findViewById<Button>(R.id.btnTakePhoto).setOnClickListener { imageIn.takePhoto() }
        findViewById<Button>(R.id.btnScanDoc).setOnClickListener { imageIn.scanDocument() }
        findViewById<Button>(R.id.btnPickGallery).setOnClickListener { imageIn.pickGallery() }
        // 整箱直播：一箱多 SN 时不用拍照碰运气，相机累计扫满 QTY 自动回。
        findViewById<Button>(R.id.btnBoxScan).setOnClickListener {
            boxScan.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "扫整箱")
                    .putExtra(LiveScanActivity.EXTRA_BOX_SCAN, true)
            )
        }
        findViewById<Button>(R.id.btnAddSn).setOnClickListener { addManualSn() }
        findViewById<Button>(R.id.btnSaveBox).setOnClickListener { saveBox() }
        findViewById<Button>(R.id.btnResetBox).setOnClickListener { resetBox() }

        // 托盘号：采集开始时填一次，整批沿用（保存/清空都不重置，换托盘时手动改）
        etTrayCode.setText(TrayPrefs.get(this))
        etTrayCode.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                TrayPrefs.set(this@SingleBoxInboundActivity, s?.toString()?.trim().orEmpty())
                updateTrayCount()
            }
        })

        // 字段补扫按钮：弹实时扫码相机 → 确认框 → 填入（不拍照后识别）
        // 第三个元素是"目标字段语义"：让扫码页能按该字段的格式给候选排序，
        // 单候选时直接填不弹框。原来只传了标题文字，扫码页无从判断该把哪个码排前面。
        val scanMap = mapOf(
            R.id.btnScanTrayCode to Triple(etTrayCode, "托盘号", "tray"),
            R.id.btnScanMaterial to Triple(etMaterial, "物料编码", "material"),
            R.id.btnScanBox to Triple(etBox, "箱号", "box"),
            R.id.btnScanDate to Triple(etDate, "生产日期", "date"),
        )
        for ((btnId, t) in scanMap) {
            val (field, label, want) = t
            findViewById<Button>(btnId).setOnClickListener {
                scanAppendToSn = false
                scanTargetField = field
                liveScan.launch(
                    Intent(this, LiveScanActivity::class.java)
                        .putExtra(LiveScanActivity.EXTRA_TITLE, label)
                        .putExtra(LiveScanActivity.EXTRA_WANT_FIELD, want)
                        // 补扫一律走「定格 + 点选填入」：画面顶住、识别内容画框，
                        // 只填点选的，绝不一把全填（2026-09-14 用户要求）
                        .putExtra(LiveScanActivity.EXTRA_PICK_MODE, true)
                )
            }
        }
        findViewById<Button>(R.id.btnScanSn).setOnClickListener {
            scanAppendToSn = true
            liveScan.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "序列号")
                    .putExtra(LiveScanActivity.EXTRA_BULK_MODE, true)
                    .putExtra(LiveScanActivity.EXTRA_EXPECTED_COUNT, snList.size)
                    .putStringArrayListExtra(LiveScanActivity.EXTRA_INITIAL_CODES, ArrayList(snList))
                    // SN 批量补扫同样定格点选，支持多选（2026-09-14 用户要求）
                    .putExtra(LiveScanActivity.EXTRA_PICK_MODE, true)
            )
        }

        rebuildSnList()
        rebuildCodeCandidates()
        updateStatus()
    }

    /** 系统相机拍照 → 全分辨率存 captures/ → 识别 */
    private fun recognizeLabel(uri: Uri) {
        tvBoxStatus.text = "识别中..."
        StaticRecognizer.recognizeUri(
            resolver = contentResolver,
            uri = uri,
            lookup69 = null,
            // 单箱一箱多个 SN：条码必须并集解码，否则某一尺度解出 2 个就提前返回、剩下全丢。
            multiCode = true,
            onResult = { result ->
                runOnUiThread {
                    // Per-label caches must not turn an uncertain new field into an old value.
                    lastKnownEan69 = ""
                    lastKnownMaterial = ""
                    recognizedEan69 = ""
                    recognizedModel = ""
                    eanMismatchWarning = ""
                    showingEan69 = false
                    findViewById<Button>(R.id.btnToggle69).text = "69"
                    val parsedBox = BoxParser.parse(
                        result.barcodes,
                        result.ocrText,
                        lookup69 = { ean -> lookup69().lookup(ean) },
                    )
                    // 已确认采样（LabelParser 结果）没有双码概念：BoxParser 分出双码时，
                    // D 列以 BoxParser 的判定为准（条码来源），不让采样结果把它盖回印制 SAP。
                    val box = if (LiveSampleEvidence.isVerified(uri)) parsedBox.copy(
                        materialCode = if (parsedBox.secondMaterialCode.isNotBlank()) parsedBox.materialCode else result.materialCode,
                        productionDate = result.productionDate,
                        materialFromEan69 = false,
                    ) else parsedBox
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
                    if (!box.hasData) {
                        // 本次没有稳定确认结果时，清空旧图字段，避免旧值被误认为本次识别结果。
                        etMaterial.setText("")
                        etSecondMaterial.setText("")
                        llSecondMaterial.visibility = android.view.View.GONE
                        etBox.setText("")
                        etDate.setText("")
                        snList.clear()
                        snFromOcr.clear()
                        recognizedEan69 = ""
                        materialFromEan69 = false
                        rebuildSnList()
                        tvBoxStatus.text = "⚠️ 未识别到稳定结果，请换图重试" +
                            (result.recognitionNote.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: "")
                        return@runOnUiThread
                    }
                    // 互补互查：OCR 读到的物料 ↔ 条码扫到的 69 码，哪边有就补另一边
                    crossFillMaterialEan(box.materialCode, box.ean69)
                    etMaterial.setText(
                        if (showingEan69 && lastKnownEan69.isNotBlank()) lastKnownEan69
                        else box.materialCode
                    )
                    // 双码标签：第二编码（印的 SAP）显示在二中心编码行；单码标签隐藏该行。
                    if (box.secondMaterialCode.isNotBlank()) {
                        llSecondMaterial.visibility = android.view.View.VISIBLE
                        etSecondMaterial.setText(box.secondMaterialCode)
                    } else {
                        etSecondMaterial.setText("")
                        llSecondMaterial.visibility = android.view.View.GONE
                    }
                    if (box.ean69.isNotBlank()) recognizedEan69 = box.ean69
                    if (box.model.isNotBlank()) recognizedModel = box.model
                    materialFromEan69 = box.materialFromEan69
                    // 箱号需要标红易混字符 —— 它跟 SN 一样是"人要看字符"的字段。
                    // 但只在它其实来自 OCR 兜底时才标：条码/扫码枪给的值不会认错字符。
                    val boxFromOcr = box.boxFromSn && box.boxCode in box.ocrFallbackSns
                    etBox.setText(
                        if (boxFromOcr) AmbiguousChar.highlight(box.boxCode) else box.boxCode
                    )
                    etDate.setText(box.productionDate)
                    snList.clear()
                    snFromOcr.clear()
                    snList.addAll(box.serialNumbers)
                    snFromOcr.addAll(box.ocrFallbackSns)
                    rebuildSnList()
                    val tips = mutableListOf<String>()
                    if (box.materialFromEan69) tips.add("🔴 商品码提供的补码：${box.materialCode}")
                    if (eanMismatchWarning.isNotBlank()) tips.add(eanMismatchWarning)
                    if (recognizedEan69.isNotBlank()) tips.add("69码：$recognizedEan69" + if (recognizedModel.isNotBlank()) " · 型号：$recognizedModel" else "")
                    if (box.materialCode.isBlank()) tips.add("⚠️ 未识别到物料(SAP)，请手动输入")
                    if (box.boxCode.isBlank()) tips.add("⚠️ 未识别到箱号，请手动输入")
                    if (box.productionDate.isBlank()) tips.add("⚠️ 未识别到日期，请手动输入")
                    if (snList.isEmpty()) tips.add("⚠️ 未识别到序列号，请手动添加")
                    tvBoxStatus.setTextColor(if (box.materialFromEan69) cc(R.color.ls_err) else cc(R.color.ls_primary))
                    tvBoxStatus.text = "✅ 识别完成：物料=${box.materialCode.ifBlank { "?" }} 箱号=${box.boxCode.ifBlank { "?" }} SN×${snList.size}\n${tips.joinToString("\n")}" +
                        (result.recognitionNote.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: "")

                    // 物料空但有条码 → 远程反查（Turso 库）
                    if (box.materialCode.isBlank()) {
                        val ean = result.barcodes.firstOrNull { it.length == 13 && it.startsWith("69") }
                            ?: box.ean69
                        if (ean.isNotBlank()) {
                            lookup69().lookupRemote(ean) { material ->
                                runOnUiThread {
                                    if (material != null && etMaterial.text.toString().isBlank()) {
                                        recognizedEan69 = ean
                                        val padded = CandidateNormalizer.normalize(material, "material")
                                        etMaterial.setText(padded)
                                        materialFromEan69 = true
                                        tvBoxStatus.setTextColor(cc(R.color.ls_err))
                                        tvBoxStatus.text = "🔴 商品码提供的补码：$padded（可修改）" +
                                            (result.recognitionNote.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: "")
                                    }
                                }
                            }
                        }
                    }
                }
            },
            onError = { msg ->
                runOnUiThread {
                    tvBoxStatus.text = "识别失败：$msg"
                    Toast.makeText(this, "识别失败：$msg", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun addManualSn() {
        val sn = etManualSn.text.toString().trim()
        if (sn.isEmpty()) {
            Toast.makeText(this, "请输入序列号", Toast.LENGTH_SHORT).show()
            return
        }
        if (sn !in snList) {
            snList.add(sn)
            rebuildSnList()
            etManualSn.setText("")
            updateStatus()
        } else {
            Toast.makeText(this, "序列号已存在", Toast.LENGTH_SHORT).show()
        }
    }

    /** 保存：每个 SN 展开为一条记录（共享物料/LPN/日期/型号），去重后追加 */
    private fun saveBox() {
        var material = etMaterial.text.toString().trim()
        // 69 视图下框里是 69 码：反查真物料，查不到拦截（防物料=69、learn(69,69)）。
        if (showingEan69 || Regex("^69\\d{11}$").matches(material)) {
            val hit = lookup69().lookup(material)
            if (hit.isNullOrBlank()) {
                Toast.makeText(this, "框里是 69 码且对照表无对应物料，请切回物料视图填写物料编码", Toast.LENGTH_LONG).show()
                return
            }
            recognizedEan69 = material
            lastKnownEan69 = material
            material = CandidateNormalizer.normalize(hit, "material")
            lastKnownMaterial = material
            showingEan69 = false
            findViewById<Button>(R.id.btnToggle69).text = "69"
            etMaterial.setText(material)
            crossFillMaterialEan(material, recognizedEan69)
        }
        val secondMaterial = etSecondMaterial.text.toString().trim()
        val box = etBox.text.toString().trim()
        val date = etDate.text.toString().trim()
        val tray = etTrayCode.text.toString().trim()

        if (snList.isEmpty()) {
            Toast.makeText(this, "序列号列表为空，无法保存", Toast.LENGTH_SHORT).show()
            return
        }
        if (material.isEmpty()) {
            Toast.makeText(this, "物料编码为空（识别不到请手动输入）", Toast.LENGTH_SHORT).show()
            return
        }
        if (box.isEmpty()) {
            Toast.makeText(this, "箱号为空（识别不到请手动输入）", Toast.LENGTH_SHORT).show()
            return
        }
        if (tray.isEmpty()) {
            Toast.makeText(this, "托盘号必填（扫描或输入托盘码）", Toast.LENGTH_SHORT).show()
            return
        }

        // 重码防护：同 SN 只保留一条（2026-09-15 用户反馈保存有重码会崩溃）
        val uniq = snList.distinct()
        val dropped = snList.size - uniq.size
        val records = uniq.map { sn ->
            LabelResult(
                barcodes = listOf(sn),
                serialNumber = sn,
                materialCode = material,
                secondMaterialCode = secondMaterial,
                // 数量 = **本箱的序列号个数**（用户要求）。
                // 原来写死 1，结果一箱 9 个 SN 导出的「数量」还是 1，
                // WMS 一比对就报"数量与 SN 不一致"并拒绝导入。
                // 用户原话："一箱里面有多少个序列号，它后面的数量就是多少。"
                quantity = uniq.size,
                productionDate = date,
                boxCode = box,
                trayCode = tray,
                ean69 = recognizedEan69,
                materialFromEan69 = materialFromEan69,
                model = recognizedModel,
            )
        }
        // 增量追加（按 SN upsert）+ 后台执行：扫描保存不再全量替换
        DbExecutor.run({
            RecordStore.append(this@SingleBoxInboundActivity, records)
            // 不一致警告未解除时不 learn，避免误识别物料污染对照表
            if (recognizedEan69.isNotBlank() && eanMismatchWarning.isBlank()) {
                lookup69().learn(recognizedEan69, material, recognizedModel)
            }
        }) { result ->
            result.onSuccess {
                LastSavedHint.refresh(this@SingleBoxInboundActivity, findViewById(R.id.tvLastSavedSn))
                tvBoxStatus.text = "✅ 已保存 ${records.size} 条（物料 $material / 箱号 $box）" +
                    if (dropped > 0) "\n（自动去重 $dropped 个重复序列号）" else ""
                Toast.makeText(this@SingleBoxInboundActivity, "已保存 ${records.size} 条记录", Toast.LENGTH_SHORT).show()
                resetBox()
                updateTrayCount()
            }.onFailure {
                Toast.makeText(this@SingleBoxInboundActivity, "保存失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun resetBox() {
        // 托盘号保留（整批沿用），其余清空
        etMaterial.setText("")
        etSecondMaterial.setText("")
        llSecondMaterial.visibility = android.view.View.GONE
        etBox.setText("")
        etDate.setText("")
        etManualSn.setText("")
        snList.clear()
        snFromOcr.clear()
        codeCandidates.clear()
        recognizedEan69 = ""
        recognizedModel = ""
        eanMismatchWarning = ""
        materialFromEan69 = false
        lastKnownEan69 = ""; lastKnownMaterial = ""
        showingEan69 = false; findViewById<Button>(R.id.btnToggle69).text = "69"
        codeCandidateSources.clear()
        rebuildSnList()
        rebuildCodeCandidates()
        updateStatus()
    }

    private fun updateStatus() {
        val n = snList.size
        tvBoxStatus.text = if (n == 0) "序列号 0 个" else "📦 序列号 $n 个，保存后每 SN 一行"
    }

    /** 当前托盘已存数量：已存箱数（记录条数）+ 已存 SN 数（有序列号的记录数）。 */
    private fun updateTrayCount() {
        if (!::tvTrayCount.isInitialized || !::etTrayCode.isInitialized) return
        val tray = etTrayCode.text.toString().trim()
        if (tray.isEmpty()) {
            tvTrayCount.text = "当前托盘已保存：已存箱数 0 条 · 已存 SN 数 0 个"
            return
        }
        // SQL COUNT 走 tray_code 索引，毫秒级；不用全量加载该托盘再取 size。
        // 箱数按箱号去重计（每 SN 一行，一箱多 SN 时记录条数等于 SN 数，不能当箱数）。
        val boxCount = com.anglesgirl.labelscanner.data.RecordStore.countDistinctBoxesByTrayCode(this, tray)
        val snCount = com.anglesgirl.labelscanner.data.RecordStore.countSerialNumbersByTrayCode(this, tray)
        tvTrayCount.text = "当前托盘已保存：已存箱数 $boxCount 条 · 已存 SN 数 $snCount 个"
    }

    /** 重建 SN 行列表（LinearLayout 动态加行） */
    private fun rebuildSnList() {
        llSnList.removeAllViews()
        for ((index, sn) in snList.withIndex()) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_sn_row, llSnList, false)
            val tvSn = row.findViewById<TextView>(R.id.tvSnItem)
            // 易混淆字符（O/0、I/l/1）标红加粗 —— OCR 分不清这些形状，人眼扫过去
            // 同样分不清（如 "CS1RVO09B4" 里字母 O 和数字 0 紧挨着）。
            // 只有 OCR 兜底得到的 SN 才标红 + 打来源标记。
            tvSn.text = android.text.TextUtils.concat(
                "${index + 1}. ",
                if (sn in snFromOcr) AmbiguousChar.highlight(sn) else sn,
                if (sn in snFromOcr) ocrTag() else "",
            )
            tvSn.setOnClickListener { editSn(index) }
            row.findViewById<Button>(R.id.btnDelSn).setOnClickListener {
                if (index in snList.indices) snList.removeAt(index)
                rebuildSnList()
                updateStatus()
            }
            llSnList.addView(row)
        }
        updateStatus()
    }

    /** 「⚠️OCR推定」标记：提示该序列号不是条码扫出来的，可靠性别看齐条码值。 */
    private fun ocrTag(): CharSequence {
        val sp = android.text.SpannableString("  ⚠️OCR推定")
        sp.setSpan(
            android.text.style.ForegroundColorSpan(cc(R.color.ls_warn)),
            0, sp.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return sp
    }

    /**
     * 人工修正某个序列号。
     *
     * OCR 对形状相同的字符（O/0、I/l/1）几乎无法分辨，自动纠正又不可靠，
     * 所以把判断交给用户：红色标注指出可疑位，点一下就能改。
     */
    private fun editSn(index: Int) {
        val old = snList.getOrNull(index) ?: return
        val input = EditText(this).apply {
            setText(old)
            setSelection(old.length)
            hint = AmbiguousChar.hint(old) ?: "修改序列号"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("修正序列号")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val nv = input.text.toString().trim()
                if (nv.isNotEmpty()) {
                    val prev = snList.getOrNull(index)
                    snList[index] = nv
                    // 既然人工改过，说明已经核对过了 —— 摘掉「OCR 推定」标记
                    if (prev != null) snFromOcr.remove(prev)
                    snFromOcr.remove(nv)
                    rebuildSnList()
                    Toast.makeText(this, "已修正", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 切换物料字段显示形态：物料编码 ⟷ 69 码。
     * 切换时顺便用对照表补出另一侧，这就是"互补互查"。
     */
    private fun toggleMaterialEanView() {
        val cur = etMaterial.text.toString().trim()
        if (cur.isEmpty()) return
        val targetEan = !showingEan69
        val other = if (targetEan) {
            lookup69().lookupByMaterial(cur) ?: lastKnownEan69.takeIf { it.isNotBlank() }
        } else {
            lookup69().lookup(cur) ?: lastKnownMaterial.takeIf { it.isNotBlank() }
        }
        if (other.isNullOrBlank()) {
            Toast.makeText(this, "对照表里没有这一项，请手工填写", Toast.LENGTH_SHORT).show()
            return
        }
        // 成功才翻转；切走前把当前侧存好，切回来不靠过期残留。
        if (targetEan) lastKnownMaterial = cur else lastKnownEan69 = cur
        showingEan69 = targetEan
        findViewById<Button>(R.id.btnToggle69).text = if (showingEan69) "物料" else "69"
        val display = if (showingEan69) other else CandidateNormalizer.normalize(other, "material")
        etMaterial.setText(display)
        if (showingEan69) lastKnownEan69 = display else lastKnownMaterial = display
        Toast.makeText(
            this,
            if (showingEan69) "已切换为 69 码：$display" else "已切换为物料编码：$display",
            Toast.LENGTH_SHORT,
        ).show()
    }

    /**
     * 互补互查：识别结果里只要有一侧，就补出另一侧并写入对照表。
     */
    private fun crossFillMaterialEan(material: String, ean69: String) {
        val m = material.trim()
        val e = ean69.trim()
        if (m.isNotEmpty()) lastKnownMaterial = m
        if (e.isNotEmpty()) { lastKnownEan69 = e; recognizedEan69 = e }
        eanMismatchWarning = ""
        fun norm(v: String) = if (v.length == 10) v + "01" else v

        if (e.isNotEmpty()) {
            val entry = lookup69().lookupEntry(e)
            if (entry != null) {
                if (recognizedModel.isBlank() && entry.model.isNotBlank()) recognizedModel = entry.model
                if (m.isEmpty()) {
                    lastKnownMaterial = CandidateNormalizer.normalize(entry.materialCode, "material")
                } else if (norm(entry.materialCode) != norm(m)) {
                    // 69 码匹配的物料与识别到的物料不一致：物料可能误识别，提示人工核对，不自动覆盖
                    eanMismatchWarning = "⚠️ 69码对应物料 ${norm(entry.materialCode)} 与识别物料 ${norm(m)} 不一致，请核对"
                }
            }
        }
        if (m.isNotEmpty() && e.isEmpty()) {
            val hit = lookup69().lookupEntryByMaterial(norm(m)) ?: lookup69().lookupEntryByMaterial(m)
            if (hit != null) {
                lastKnownEan69 = hit.first
                recognizedEan69 = hit.first
                if (recognizedModel.isBlank() && hit.second.model.isNotBlank()) recognizedModel = hit.second.model
            }
        }
        if (m.isNotEmpty() && recognizedEan69.isNotEmpty() && eanMismatchWarning.isEmpty()) {
            lookup69().learn(recognizedEan69, norm(m), recognizedModel)
        }
    }

    /** 重建「已识别条码」候选区：点击任一码 → 弹选择用途（修正识别错误） */
    private fun rebuildCodeCandidates() {
        llCodeCandidates.removeAllViews()
        if (codeCandidates.isEmpty()) {
            llCodeCandidates.visibility = android.view.View.GONE
            return
        }
        llCodeCandidates.visibility = android.view.View.VISIBLE
        for ((index, code) in codeCandidates.withIndex()) {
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

    /** 条码用途选择：修正识别错误的入口。
     *  手动加入前统一走 CandidateNormalizer：自动整理（去空格/前缀）+ 合规校验，
     *  不合规弹修改框（2026-09-15：OCR 隔开的值 `sn123456789 10`、日期 `2026-49-15`
     *  不该原样贴进去）。 */
    private fun showCodeActionDialog(code: String) {
        AlertDialog.Builder(this)
            .setTitle("条码: $code")
            .setItems(
                arrayOf(
                    "📦 设为箱号",
                    "🏷️ 设为物料编码",
                    "📅 设为生产日期",
                    "➕ 加入序列号列表",
                    "❌ 取消"
                )
            ) { _, which ->
                when (which) {
                    0 -> CandidateNormalizer.applyWithCheck(this, code, "box") { v ->
                        etBox.setText(v); Toast.makeText(this, "箱号已设为 $v", Toast.LENGTH_SHORT).show()
                    }
                    1 -> CandidateNormalizer.applyWithCheck(this, code, "material") { v ->
                        etMaterial.setText(v); Toast.makeText(this, "物料已设为 $v", Toast.LENGTH_SHORT).show()
                    }
                    2 -> CandidateNormalizer.applyWithCheck(this, code, "date") { v ->
                        etDate.setText(v); Toast.makeText(this, "日期已设为 $v", Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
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

    /** 取主题色（跟随深浅模式）。 */
    private fun cc(resId: Int): Int = androidx.core.content.ContextCompat.getColor(this, resId)
}
