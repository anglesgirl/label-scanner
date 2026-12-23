package com.anglesgirl.labelscanner

import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Button
import android.graphics.Bitmap
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.content.ContextCompat
import com.anglesgirl.labelscanner.camera.BarcodePickOverlay
import com.anglesgirl.labelscanner.util.Diag
import com.anglesgirl.labelscanner.camera.ZxingDecoder
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🔍 实时扫码页：输入框旁「扫」按钮弹出的相机。
 *
 * 无需拍照：预览画面自动识别条码 → 弹出「扫码结果确认」框
 *   - 确定 → 条码返回给调用界面（填入目标字段 / 加入 SN 列表）
 *   - 取消 → 继续扫描（同一码 1.5s 内不重弹，防误触）
 */
class LiveScanActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "LiveScan"
        const val EXTRA_TITLE = "extra_title"          // 提示文字，如"扫描托盘号"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_CODES = "extra_result_codes"
        const val EXTRA_BULK_MODE = "extra_bulk_mode"

        /**
         * 挑码模式：扫到的码**列出**在屏幕上，用户点哪个就用哪个（微信扫码的手感）。
         * 与 bulkMode 的区别：bulkMode 是扫到即自动累加并返回，用户没机会挑选；
         * 集成码这类场景常有多个码同屏出现，必须让用户点选才能取对。
         */
        const val EXTRA_PICK_MODE = "extra_pick_mode"

        /** true = 本页是来扫集成码的：同帧多个码时优先取 2D / 含逗号的那个。 */
        const val EXTRA_WANT_INTEGRATED = "extra_want_integrated"

        /**
         * 连续扫模式（拆码页扫多箱用）：扫到集成码**自动记录并继续扫**，
         * 用户连扫多箱后点「完成」一次性带回全部，不用每箱退出重进相机。
         */
        const val EXTRA_CONTINUOUS = "extra_continuous"

        /**
         * 目标字段语义（"tray" / "material" / "date" / "model" / ""）。
         *
         * 为什么需要：补扫按钮原先只传 `EXTRA_TITLE`（"托盘号"这种**显示文字**），
         * 扫码页并不知道你要的是哪类值，于是排序只用"像不像集成码"（集成码 > 2D > 长值），
         * 跟托盘号毫无关系；而且单码场景还要弹框让用户点"全部使用" ——
         * 用户的感受是「大多数时候不需要这个按钮，但需要的时候又很麻烦」。
         *
         * ⚠️ 注意：这只影响**排序**，**不会丢弃任何码** —— 同帧全部码照样带回上层
         * （采集层不取舍是硬规定，丢数据比取错更贵），其余候选仍进宿主的候选区。
         */
        const val EXTRA_WANT_FIELD = "extra_want_field"
        const val EXTRA_EXPECTED_COUNT = "extra_expected_count"
        const val EXTRA_INITIAL_CODES = "extra_initial_codes"

        /**
         * 整箱直播模式（单箱入库「扫整箱」）：相机一直开着，条码边扫边累计分类，
         * SN 够 QTY 才自动回；没够数绝不弹框、不关闭，用户继续移动相机扫完。
         * 结果：EXTRA_RESULT_CODES = 序列号列表，另附箱号/物料/日期/QTY。
         */
        const val EXTRA_BOX_SCAN = "extra_box_scan"
        const val EXTRA_BOX_CODE = "extra_box_code"
        const val EXTRA_BOX_MATERIAL = "extra_box_material"
        const val EXTRA_BOX_SECOND_MATERIAL = "extra_box_second_material"
        const val EXTRA_BOX_DATE = "extra_box_date"
        const val EXTRA_BOX_QTY = "extra_box_qty"
        const val EXTRA_BOX_EAN69 = "extra_box_ean69"
        const val EXTRA_BOX_MODEL = "extra_box_model"

        /**
         * 整板直播模式（单条入库「扫整板」）：一板多台、每台物料/日期可不同，
         * 边扫边按 SN 累计成台，字段按同帧位置就近关联 + 多帧投票定
         * （见 BoardScanClassifier），台数未知不自动回，手动点完成。
         * 结果：EXTRA_BOARD_UNITS 每条 "SN\t物料\t日期\t69\t型号\t待确认字段"。
         */
        const val EXTRA_BOARD_SCAN = "extra_board_scan"
        const val EXTRA_BOARD_UNITS = "extra_board_units"

        /** true = 使用 USB UVC 外接摄像头（内窥镜）作为取景源，交互与手机摄像头完全一致。
         *  由设置页「摄像头来源」决定（旧参数 EXTRA_USB_CAMERA 兼容保留）。 */
        const val EXTRA_USB_CAMERA = "extra_usb_camera"
    }

    private lateinit var previewView: PreviewView
    private lateinit var tvScanHint: TextView
    /** 当前相机，用于点按测光 */
    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    /** 作废异步 CameraProvider 回调，防止切源后旧 future 绑定手机相机。 */
    @Volatile private var cameraGeneration = 0
    private var sourceStarted = false
    private var activityResumed = false
    private var permissionRequestPending = false
    private var scanTitle = ""

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionRequestPending = false
        if (granted) {
            if (activityResumed) startCamera()
        } else {
            Toast.makeText(this, "手机和 USB 摄像头都需要相机权限", Toast.LENGTH_LONG).show()
        }
    }

    /** 补光灯（灯光开关 + 亮度调节），USB 外接摄像头无闪光灯时禁用。 */
    private var torchControl: com.anglesgirl.labelscanner.util.TorchControl? = null

    // ===== USB UVC 摄像头模式（内窥镜当普通摄像头用） =====
    private var usbMode = false
    private lateinit var usbCameraView: com.anglesgirl.labelscanner.camera.UsbCameraPreviewView
    private var usbCameraController: com.anglesgirl.labelscanner.camera.UsbCameraController? = null

    /**
     * 本次扫码的目标字段（"tray"/"material"/"date"/"model"），空 = 通用模式。
     * 只影响候选排序与"单候选是否直接返回"，**不影响收码的完整性**。
     */
    private var wantField: String = ""

    /**
     * OCR 兜底通道（用户原则：**有条码优先条码，没条码才用 OCR**）。
     *
     * 为什么需要：不是所有字段都在标签上有条码 —— 用户明确指出的「型号」就"不可能有条码，
     * 直接就是 OCR 识别"。托盘号/物料/日期虽有码，但码可能磨损或被塑料膜反光糊掉，
     * 这时标签上的印字（如 TP36217944）就是唯一的读取途径。
     *
     * 代价控制：**OCR 只在连续多帧没解出任何条码之后才跑**，有条码时一次都不跑 ——
     * 既保住"条码优先"的准确率，也不让 OCR 拖慢正常扫码（OCR 单次约百毫秒级）。
     */
    private val ocrRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val ocrBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 小标签模式：OCR 前 2 倍放大，小字识别率更高 */
    private var smallLabelMode = false
    /** 连续无条码的 zxing 周期数，达到阈值才启用 OCR。 */
    private var noCodeStreak = 0
    /** 无条码多少轮后启用 OCR：型号（已知无码）更快，其余多等等以免打断正常扫条码。 */
    private fun ocrAfterRounds(): Int = if (wantField == "model") 3 else 8

    /** 弹框期间暂停分析，避免重复弹窗 */
    private val paused = AtomicBoolean(false)
    private var lastRejected = ""
    private var lastRejectedAt = 0L

    private var bulkMode = false
    /** 挑码模式：列出扫到的码供用户点选。 */
    private var pickMode = false
    /** 连续扫模式（拆码页多箱）：扫到集成码自动记录、继续扫，点「完成」一次性带回。 */
    private var continuousMode = false

    /** 整箱直播模式：累计分类 SN/箱号，够 QTY 才自动回（见 BoxScanClassifier）。 */
    private var boxScanMode = false
    @Volatile private var boxState = com.anglesgirl.labelscanner.model.BoxScanState()
    /** 整箱分块轮转游标：每帧只跑几块补漏，跨帧覆盖全部（见 decodeTiledStaged）。 */
    private var boxTileCursor = 0
    /** 整箱直播已上报过的码（zxing 线程 + ML Kit 回调线程，访问须 synchronized）。 */
    private val boxReportedCodes = mutableSetOf<String>()
    /**
     * 整箱直播的 ML Kit 并行引擎（2026-12-19 用户：微信能扫出箱号、App 扫不出）。
     * ML Kit 是 Google 模型、与微信同档的检测能力，zxing 对密集长码的定位
     * 偶尔整列漏检；两引擎并集累计，谁解出算谁。只在整箱模式开（普通模式
     * ML Kit 弱码误报的历史教训不变，见 analyzeBitmap 注释）。
     */
    private val boxMlkitScanner by lazy {
        com.google.mlkit.vision.barcode.BarcodeScanning.getClient(
            com.google.mlkit.vision.barcode.BarcodeScannerOptions.Builder()
                .setBarcodeFormats(
                    Barcode.FORMAT_CODE_128, Barcode.FORMAT_EAN_13, Barcode.FORMAT_UPC_A,
                    Barcode.FORMAT_CODE_39, Barcode.FORMAT_ITF,
                    Barcode.FORMAT_QR_CODE, Barcode.FORMAT_DATA_MATRIX, Barcode.FORMAT_PDF417,
                )
                .build()
        )
    }
    private val boxMlkitBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 整箱直播 OCR 节流：每 400ms 最多跑一次（QTY/SAP/日期靠它，条码没有这些信息）。
     *  原 2 秒一轮且挂在 zxing 解码线程里，整箱分块解码一帧数秒，OCR 被饿死，
     *  9 PCS 要等很久才定（2026-12-22 真机）；三次判定理论上 1 秒出头就该定。 */
    private var boxLastOcrAt = 0L
    private val boxOcrBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 整板直播模式：按台累计（见 BoardScanClassifier），与整箱共用三路引擎。 */
    private var boardScanMode = false
    private var boardState = com.anglesgirl.labelscanner.model.BoardScanState()
    /** 整板 zxing 帧计数：分块解码抽稀用（见 analyzeBitmap 整板分支）。 */
    private var boardZxingFrame = 0
    /**
     * 整板新 SN 识别窗口队列（2026-12-22 用户逻辑：扫到新序列号时就开始
     * 识别它的物料编码和日期）。新 SN 入画即入队：OCR 绕过节流立即跑，
     * 且优先裁该台周围区域 OCR（小区域印字像素占比大、轮次快），该台
     * 物料+日期齐了或窗口过期（6 秒）出队，轮到下一台。坐标为归一化
     * 中心（zxing 帧系，与 OCR 帧同系；ML Kit 坐标系不同只触发立即
     * OCR 不设裁剪焦点）。
     */
    private data class BoardFocus(val sn: String, val nx: Float, val ny: Float, val at: Long)
    private val boardFocusQueue = mutableListOf<BoardFocus>()

    /** 条码帧入累计前调用（主线程）：发现新 SN → 开识别窗口 + OCR 立即跑。 */
    private fun noteBoardNewSns(
        positioned: List<com.anglesgirl.labelscanner.model.PositionedValue>,
        fw: Int, fh: Int, withFocus: Boolean,
    ) {
        val known = boardState.units.map { it.sn }.toSet()
        val now = android.os.SystemClock.elapsedRealtime()
        var added = false
        for (p in positioned) {
            val v = p.value.trim()
            val sn = when {
                v.contains("||") ->
                    com.anglesgirl.labelscanner.model.LabelParser.parseSapCode(v).serialNumber
                else -> com.anglesgirl.labelscanner.model.LabelParser.classify(v)
                    ?.takeIf { it.first == "sn" }?.second ?: ""
            }
            if (sn.isBlank() || sn in known) continue
            if (withFocus && synchronized(boardFocusQueue) { boardFocusQueue.none { it.sn == sn } }) {
                synchronized(boardFocusQueue) {
                    boardFocusQueue += BoardFocus(
                        sn,
                        (p.cx / fw.coerceAtLeast(1)).coerceIn(0f, 1f),
                        (p.cy / fh.coerceAtLeast(1)).coerceIn(0f, 1f),
                        now,
                    )
                }
            }
            added = true
        }
        if (added) boxLastOcrAt = 0L // 新台窗口：下一帧 OCR 不等节流
    }

    // 挑码模式：预览浮层 + 底部「已选/填入」栏
    private lateinit var pickOverlay: BarcodePickOverlay
    private lateinit var ivSnapshot: android.widget.ImageView
    private lateinit var llPickBar: android.view.View
    private lateinit var tvPickInfo: TextView
    private lateinit var btnPickDone: Button
    private lateinit var btnPickClear: Button
    private lateinit var btnRescan: Button
    /** 已选内容，按点选顺序。字段补扫（wantField 非空）单选，批量场景多选。 */
    private val pickedBoxes = mutableListOf<String>()
    /** 挑码模式下累计扫到的所有码（保持出现顺序、去重）。 */
    private val seenCodes = linkedSetOf<String>()
    private var expectedCount = 0
    private val initialCodes = linkedSetOf<String>()
    /** 定格画面当前展示的候选（条码 + 后续 OCR 补上的文字框）。 */
    private var currentPickItems: List<BarcodePickOverlay.Pickable> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge：状态栏/导航栏不遮内容。
        // 注意扫描页是全屏相机，**不能给根布局整体加 padding**（会让取景画面缩水），
        // 只让顶栏与底栏各自避开系统栏。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_live_scan)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.scanTopBar)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.llPickBar)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = bars.bottom, left = bars.left, right = bars.right)
            insets
        }

        previewView = findViewById(R.id.pvScan)
        tvScanHint = findViewById(R.id.tvScanHint)
        usbCameraView = findViewById(R.id.usbCameraView)
        scanTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        // 目标字段语义（补扫时传入）：只用于给候选排序，不做筛选、不丢数据。
        wantField = intent.getStringExtra(EXTRA_WANT_FIELD).orEmpty()
        bulkMode = intent.getBooleanExtra(EXTRA_BULK_MODE, false)
        pickMode = intent.getBooleanExtra(EXTRA_PICK_MODE, false)
        // 本页是否为扫集成码：识别到多个码时优先取 2D / 含逗号的那个
        wantIntegrated = intent.getBooleanExtra(EXTRA_WANT_INTEGRATED, false)
        continuousMode = intent.getBooleanExtra(EXTRA_CONTINUOUS, false)
        boxScanMode = intent.getBooleanExtra(EXTRA_BOX_SCAN, false)
        boardScanMode = intent.getBooleanExtra(EXTRA_BOARD_SCAN, false)
        expectedCount = intent.getIntExtra(EXTRA_EXPECTED_COUNT, 0)
        initialCodes += intent.getStringArrayListExtra(EXTRA_INITIAL_CODES).orEmpty()
        usbMode = com.anglesgirl.labelscanner.util.CameraPrefs.isUsb(this)
        updateCameraModeUi()
        // 连续扫：右上角按钮变成「完成」，已扫 N 箱会显示在按钮上；没扫到直接退出即取消
        findViewById<Button>(R.id.btnCloseScan).setOnClickListener {
            if (boxScanMode) finishBoxScan()
            else if (boardScanMode) finishBoardScan()
            else if (continuousMode) finishContinuous()
            else finish()
        }
        if (boxScanMode) {
            // 整箱直播：右上角常驻「完成」手动结束（QTY 读不到、标签破损时用）；
            // 够 QTY 时自动回，不用等用户点。
            findViewById<Button>(R.id.btnCloseScan).text = "✓ 完成"
            tvScanHint.text = "对准整箱标签，靠近条码列慢慢移动：序列号会累计，够 QTY 自动回"
        }
        if (boardScanMode) {
            // 整板直播：台数未知不自动回，扫完点完成；提示里显示稳定时长。
            findViewById<Button>(R.id.btnCloseScan).text = "✓ 完成"
            tvScanHint.text = "对准整板慢慢移动：每台按序列号累计，物料/日期就近关联，扫完点完成"
        }
        findViewById<Button>(R.id.btnSwitchCamera).setOnClickListener { switchCameraSource() }

        if (pickMode) {
            pickOverlay = findViewById(R.id.pickOverlay)
            ivSnapshot = findViewById(R.id.ivSnapshot)
            llPickBar = findViewById(R.id.llPickBar)
            tvPickInfo = findViewById(R.id.tvPickInfo)
            btnPickDone = findViewById(R.id.btnPickDone)
            btnPickClear = findViewById(R.id.btnPickClear)
            btnRescan = findViewById(R.id.btnRescan)

            // 微信扫码式：识别到内容后画面定格、每个内容画框标记，
            // 点框即选中/取消 —— **只把点选的填进去，绝不一把全填**。
            // 字段补扫（wantField 非空）填的是单个框 → 单选（点新替旧）；
            // SN 批量等场景 → 多选（点一下选上、再点取消）。
            pickOverlay.onPick = { code -> togglePick(code) }

            btnPickDone.setOnClickListener { confirmPicks() }
            btnPickClear.setOnClickListener {
                pickedBoxes.clear()
                pickOverlay.setPicked(pickedBoxes)
                updatePickBar()
            }
            btnRescan.setOnClickListener { resumeLiveScan() }

            // 主按钮文案按场景：
            //  - 扫集成码（拆码页挑码）→ 「✓ 一起拆」
            //  - 字段补扫 → 「填入所选」
            //  - SN 批量补扫 → 「✓ 加入序列号」
            btnPickDone.text = when {
                wantIntegrated -> "✓ 一起拆"
                wantField.isNotEmpty() -> "填入所选"
                else -> "✓ 加入序列号"
            }
            llPickBar.visibility = android.view.View.VISIBLE
            updatePickBar()
        }

        // 补光灯：手机摄像头可用(有闪光灯时显示)，USB 外接摄像头禁用
        torchControl = com.anglesgirl.labelscanner.util.TorchControl(
            this,
            findViewById<android.view.View>(R.id.btnTorch),
            findViewById<android.widget.SeekBar>(R.id.sbTorchBrightness),
        )
        if (usbMode) torchControl?.disableForUsbCamera()

        // 小标签模式：OCR 前 2 倍放大，小字识别率更高
        findViewById<Button>(R.id.btnSmallLabel).setOnClickListener {
            smallLabelMode = !smallLabelMode
            it.isSelected = smallLabelMode
            (it as Button).text = if (smallLabelMode) "🔍 小标签✓" else "🔍 小标签"
            Toast.makeText(
                this,
                if (smallLabelMode) "小标签模式开：OCR 放大 2 倍" else "小标签模式关",
                Toast.LENGTH_SHORT
            ).show()
        }

    }

    private fun startCamera() {
        if (!activityResumed || isFinishing || isDestroyed || sourceStarted) return
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!permissionRequestPending) {
                permissionRequestPending = true
                requestCameraPermission.launch(android.Manifest.permission.CAMERA)
            }
            return
        }
        sourceStarted = true
        val generation = ++cameraGeneration
        if (usbMode) {
            usbCameraView.visibility = android.view.View.VISIBLE
            previewView.visibility = android.view.View.GONE
            usbCameraController = com.anglesgirl.labelscanner.camera.UsbCameraController(
                this,
                usbCameraView,
                onStatus = { message ->
                    if (usbMode && activityResumed && generation == cameraGeneration) tvScanHint.text = message
                },
                onFrame = { frame ->
                    // Controller 把 Bitmap 所有权交给回调。analyzeBitmap 会跨线程继续使用帧，
                    // 使用独立分析副本，管线负责回收该副本；立即释放 controller 的原帧。
                    if (!usbMode || !activityResumed || paused.get() || frame.isRecycled) {
                        if (!frame.isRecycled) frame.recycle()
                    } else {
                        val analysisFrame = runCatching {
                            frame.copy(frame.config ?: Bitmap.Config.ARGB_8888, false)
                        }.getOrNull()
                        frame.recycle()
                        if (analysisFrame != null) analyzeBitmap(analysisFrame)
                    }
                },
            ).also { it.start() }
            return
        }

        usbCameraView.visibility = android.view.View.GONE
        previewView.visibility = android.view.View.VISIBLE
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            // 切源/暂停后即使旧 future 迟到，也不能再 bind 手机摄像头。
            if (generation == cameraGeneration && !activityResumed) {
                sourceStarted = false
                return@addListener
            }
            if (generation != cameraGeneration || usbMode || !activityResumed ||
                ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
            ) return@addListener
            try {
                val provider = future.get()
                if (generation != cameraGeneration || usbMode || !activityResumed) return@addListener
                cameraProvider = provider
                // 预览与定格（analysis 帧）锁同一分辨率：用户看着预览对位，定格后
                // 画面取景必须和预览一致，否则框就"不在对应位置"（2026-09-28 反馈）。
                val resolutionSelector = androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        androidx.camera.core.resolutionselector.ResolutionStrategy(
                            android.util.Size(1920, 1080),
                            androidx.camera.core.resolutionselector.ResolutionStrategy
                                .FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        )
                    )
                    .build()
                val preview = Preview.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }
                // 分析帧单独提分辨率（2026-12-19 密集长码两轮实测）：标签在帧内
                // 宽 1080 时整帧/半幅全灭、1440 才稳。vc49 请求 2560×1440 真机
                // 仍扫不出，疑 CameraX 流组合把分析帧降到了 1080p——改请求
                // 3840×2160 取最接近的更高档，并把实际帧尺寸打进诊断日志核验；
                // 预览保持 1080p，定格框位按比例映射不受影响。
                // ⚠️ 单字段补扫（托盘/物料/箱号/日期）不吃 4K（2026-12-21 用户报
                // 托盘号识别超级慢）：4K 帧每帧 toBitmap+tryHarder 全图解码，
                // 单帧数百毫秒起，3/5 确认要凑 3 帧成功，体感数秒。托盘码是
                // 大码，1080p 像素充足（vc49 前就是 1080p 且不慢）；密集长码
                // 只在整箱/批量 SN 场景出现，那两条路保留 4K。
                val analysisSize = if (wantField.isNotEmpty()) {
                    android.util.Size(1920, 1080)
                } else {
                    android.util.Size(3840, 2160)
                }
                val analysisSelector = androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        androidx.camera.core.resolutionselector.ResolutionStrategy(
                            analysisSize,
                            androidx.camera.core.resolutionselector.ResolutionStrategy
                                .FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        )
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(analysisSelector)
                    .build()
                analysis.setAnalyzer(ContextCompat.getMainExecutor(this)) { imageProxy ->
                    analyzeFrame(imageProxy)
                }
                provider.unbindAll()
                if (generation != cameraGeneration || usbMode || !activityResumed) return@addListener
                val cam = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                camera = cam
                torchControl?.attach(cam)
                setupTapToMeter(previewView, cam)
            } catch (e: Exception) {
                if (generation == cameraGeneration) {
                    Toast.makeText(this, "相机启动失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCameraSource() {
        cameraGeneration++
        sourceStarted = false
        cancelPendingOcr()
        resetConfirmWindow()
        noCodeStreak = 0
        usbCameraController?.stop()
        usbCameraController = null
        cameraProvider?.let { provider -> runCatching { provider.unbindAll() } }
        cameraProvider = null
        camera = null
        previewView.setOnTouchListener(null)
        torchControl?.attach(null)
    }

    private fun updateCameraModeUi() {
        tvScanHint.text = when {
            usbMode -> "USB 摄像头模式：对准条码，自动识别"
            continuousMode -> "对准集成码自动记录，扫完一箱接着扫下一箱"
            scanTitle.isEmpty() -> "对准条码，自动识别"
            else -> "对准${scanTitle}条码，自动识别"
        }
        findViewById<Button>(R.id.btnSwitchCamera).text = if (usbMode) "📷 切换手机" else "🔌 切换 USB"
        if (usbMode) torchControl?.disableForUsbCamera() else torchControl?.attach(null)
    }

    private fun switchCameraSource() {
        // 挑码冻结/确认时禁止切源，避免让已选框对应的画面突然消失。
        if (pickMode && (paused.get() || currentPickItems.isNotEmpty() || pickedBoxes.isNotEmpty())) {
            Toast.makeText(this, "请先点“重扫”清空当前选择，再切换摄像头", Toast.LENGTH_SHORT).show()
            return
        }
        val nextUsb = !usbMode
        com.anglesgirl.labelscanner.util.CameraPrefs.set(
            this,
            if (nextUsb) com.anglesgirl.labelscanner.util.CameraPrefs.SOURCE_USB
            else com.anglesgirl.labelscanner.util.CameraPrefs.SOURCE_PHONE,
        )
        stopCameraSource()
        usbMode = nextUsb
        updateCameraModeUi()
        if (activityResumed) startCamera()
    }

    /**
     * 点按测光：用户点击预览画面时，对该点做自动对焦+测光。
     * 光照不均（一片暗一片亮）时，全局测光会被亮斑/阴影带偏，
     * 点标签位置可让相机对该区域正确曝光，提升 OCR/扫码成功率。
     */
    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun setupTapToMeter(previewView: PreviewView, camera: Camera) {
        previewView.setOnTouchListener { _, event ->
            if (event.action == android.view.MotionEvent.ACTION_UP) {
                val factory = SurfaceOrientedMeteringPointFactory(
                    previewView.width.toFloat(),
                    previewView.height.toFloat()
                )
                val point = factory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                runCatching {
                    camera.cameraControl.startFocusAndMetering(action)
                }
            }
            true
        }
    }

    /** 同一帧里识别到的码，带类型标注（采集场景要全量收下，不能只留一个）。 */
    data class TypedCode(val value: String, val is2D: Boolean, val format: Int)

    /**
     * 全量收码：把这一帧识别到的所有码都交给用户确认，而不是挑一个丢掉其余。
     * 集成码（含逗号 / 2D）排前面，方便一眼看到真正要的那个。
     */
    /**
     * ML Kit 格式码是否为二维码。
     * 集成码（逗号分隔的多 SN）在标签上通常是 2D 码，据此把它排在候选前面，
     * 但**只是排序、不是筛选** —— 同帧所有码照样全部带回上层。
     */
    private fun is2D(format: Int): Boolean = format == Barcode.FORMAT_QR_CODE ||
        format == Barcode.FORMAT_DATA_MATRIX ||
        format == Barcode.FORMAT_AZTEC ||
        format == Barcode.FORMAT_PDF417

    /**
     * OCR 兜底：把画面里的**印字**识别出来作为候选值。
     *
     * 触发条件见 `analyzeFrame`：连续多轮没解出任何条码才跑（型号字段阈值更短，
     * 因为它天然没有条码）。有条码时一次都不跑 —— 保住条码的准确率，也不拖慢正常扫码。
     *
     * ⚠️ 仍遵循"采集层不取舍"：OCR 到的**每一行都带回上层**（按目标字段评分排序，
     * 最像的排最前），不是只留一个 —— 其余照样进宿主的候选区供人工修正。
     * 典型用途：托盘码被塑料膜反光糊掉时，读标签上印的 TP36217944。
     */
    private fun runOcrFallback(bmp: Bitmap, rotationDegrees: Int = 0, generation: Int = cameraGeneration) {
        if (!ocrBusy.compareAndSet(false, true)) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        // 小标签模式：2 倍放大后再 OCR，小字识别率更高
        val ocrBmp = if (smallLabelMode) {
            runCatching {
                com.anglesgirl.labelscanner.camera.ImageEnhance.upscale2x(bmp)
            }.getOrDefault(bmp)
        } else bmp
        val task = runCatching { ocrRecognizer.process(InputImage.fromBitmap(ocrBmp, 0)) }
            .getOrElse { error ->
                ocrBusy.set(false)
                if (!ocrBmp.isRecycled) ocrBmp.recycle()
                if (ocrBmp !== bmp && !bmp.isRecycled) bmp.recycle()
                android.util.Log.w(TAG, "ocr fallback failed: ${error.message}")
                return
            }
        task
            .addOnSuccessListener { text ->
                ocrBusy.set(false)
                if (paused.get() || generation != cameraGeneration || !activityResumed) return@addOnSuccessListener

                // 补扫定格点选：OCR 文字也要能框出来点选（型号等无码字段靠它），
                // 每个识别行 = 一个画面可点区域，只标该区域里最像目标字段的值。
                // ⚠️ 与条码一致：**延迟 1.5s 才定格**（2026-09-15 用户反馈
                // "字段补扫还是特别快、最下面（型号）没变化" —— 型号/日期这类
                // 无条码字段走 OCR 兜底，原来一识别到就弹，人没对准）。延迟期间
                // 若 zxing 解出条码（条码优先）则取消本次 OCR 弹框。
                if (pickMode) {
                    val picks = buildOcrPicks(text)
                    if (picks.isNotEmpty()) scheduleOcrPick(picks, bmp, rotationDegrees)
                    return@addOnSuccessListener
                }

                // 非 pickMode（拆码页 OCR 兜底）：逐行取，整行 + 拆段都是候选。
                // 但 OCR 会把同一行里并排的两个字段合成一行（如 `TP36217944   2025-09-17`），
                // 整行打分必然落空 —— 所以除了整行，还把按空白拆出的各段也一并作为候选：
                // 拆出的段更能命中目标字段的格式（托盘号 TP+8 位数字），整行则留给
                // "字段本身含空格"的情况（如日期 `2026 6 22`）。只增候选、不删数据，
                // 排序仍由 fieldScore 决定，不匹配的段自然排到最后。
                val lines = text.textBlocks
                    .flatMap { it.lines }
                    .flatMap { line ->
                        val t = line.text.trim()
                        if (t.isEmpty()) emptyList()
                        else listOf(t) + t.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    }
                    .map { it.trim() }
                    .filter { it.length in 4..40 }
                    .distinct()
                if (lines.isEmpty()) return@addOnSuccessListener
                val scored = if (wantField.isNotEmpty()) {
                    lines.sortedByDescending { fieldScore(it, wantField) }
                } else {
                    lines.sortedByDescending { it.length }
                }
                if (Diag.enabled) {
                    Diag.event(
                        "scan_ocr",
                        mapOf(
                            "field" to wantField.ifEmpty { "-" },
                            "lines" to lines.size,
                            "top" to scored.take(3).joinToString(" | ").take(160),
                        ),
                    )
                }
                // OCR 已经是"等不到条码才退而求其次"的结果，不必再让上层等单码轮次
                singleOnlyStreak = singleOnlyTolerance
                val typed = scored.map { TypedCode(it, false, 0) }
                runOnUiThread { onCodesCollected(typed) }
            }
            .addOnFailureListener { e ->
                ocrBusy.set(false)
                android.util.Log.w(TAG, "ocr fallback failed: ${e.message}")
            }
            .addOnCompleteListener {
                if (!ocrBmp.isRecycled) ocrBmp.recycle()
                if (ocrBmp !== bmp && !bmp.isRecycled) bmp.recycle()
            }
    }

    /**
     * OCR 行 → (最优候选, 整行位置框)。
     *
     * 每个 Text.Line 就是一个"画面可点区域"：整行与按空白拆出的各段都是候选
     * （一行并排两字段被 OCR 合成一行时，拆段才有正确答案），但一个框只能标一个
     * 值 —— 取 fieldScore 最高的段（字段补扫）或最长的段（批量场景）作为该框
     * 的可点项，其余丢弃（值都在同一画面区域里，点框即得最优值）。
     */
    private fun buildOcrPicks(text: com.google.mlkit.vision.text.Text): List<Pair<String, android.graphics.Rect>> {
        val out = mutableListOf<Pair<String, android.graphics.Rect>>()
        for (line in text.textBlocks.flatMap { it.lines }) {
            val t = line.text.trim()
            if (t.isEmpty()) continue
            val box = line.boundingBox ?: continue
            val cands = listOf(t) + t.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val best = if (wantField.isNotEmpty()) {
                cands.maxByOrNull { fieldScore(it, wantField) } ?: t
            } else {
                cands.maxByOrNull { it.length } ?: t
            }
            if (best.length in 4..40) out.add(best to android.graphics.Rect(box))
        }
        return out.distinctBy { it.first }
    }

    /**
     * 候选值"有多像"目标字段 —— **只用于排序，不筛除任何值**。
     *
     * 规则一律取宽：宁可把不像的排在后面，也不要因为规则太窄而把正确答案压下去。
     * （"长度写死 12 位"、"SN 必须以物料编码开头"这两类过窄规则，都已被真实标签证伪 ——
     *  实测 SAP 号 10 位与 12 位都存在，而真实 SN 一律不以物料编码开头。）
     */
    private fun fieldScore(value: String, want: String): Int {
        val v = value.trim()
        if (v.isEmpty()) return -1000
        return when (want) {
            "tray" -> when {
                // 托盘号格式（用户明确给出）：**TP + 8 位数字**，实测样本 TP36217944
                v.matches(Regex("^TP\\d{8}$", RegexOption.IGNORE_CASE)) -> 200
                v.startsWith("TP", ignoreCase = true) -> 100
                // 箱号类（CA/PA 前缀）在采集里跟托盘号同源，一并靠前
                v.startsWith("CA", ignoreCase = true) || v.startsWith("PA", ignoreCase = true) -> 80
                v.length in 8..20 -> 20
                else -> 0
            }
            "material" -> when {
                // 物料（SAP）编码：11 位末尾 01（本厂标准，如 20822700301）
                // 或 12 位末尾 01；10 位 → 导出时后面补 01；12 位 → 不补。
                // 10 位订单号也会匹配，靠 LabelParser 的末尾 01 优先规则区分。
                v.matches(Regex("^\\d{9}01$")) || v.matches(Regex("^\\d{10}01$")) -> 120
                v.matches(Regex("^\\d{10}$")) || v.matches(Regex("^\\d{12}$")) -> 100
                // 69 开头的 13 位是**商品条码（69 码）**，不是物料 —— 明确压低，
                // 避免"要物料时把 69 码填进去"（两者靠双向查关联，不是一回事）
                v.startsWith("69") && v.length == 13 -> -50
                // 混合码的前 10~12 位纯数字前缀即物料（如 201051012201V00224）
                v.matches(Regex("^\\d{10,12}[A-Za-z].*")) -> 60
                else -> 0
            }
            "date" -> when {
                v.matches(Regex("^\\d{8}$")) -> 100
                v.matches(Regex("^\\d{4}[-/.\\u5e74]\\d{1,2}[-/.\\u6708]\\d{1,2}\\u65e5?$")) -> 90
                else -> 0
            }
            "box" -> when {
                // 箱号：16 位纯数字（如 1110054025000029）就是箱号，最高。
                v.matches(Regex("^\\d{16}(-\\d+)?$")) -> 200
                // 箱号：单台机器时**箱号就等于序列号**，粉盒（一箱多台）时箱号是另一套。
                // 两种形态都与托盘号同源（TP/CA/PA 前缀 + 数字），所以这里与 tray 一致，
                // 只是额外让"纯数字/字母数字混合的长串"（SN 形态）也靠前。
                v.matches(Regex("^TP\\d{8}$", RegexOption.IGNORE_CASE)) -> 200
                v.startsWith("TP", ignoreCase = true) -> 100
                v.startsWith("CA", ignoreCase = true) || v.startsWith("PA", ignoreCase = true) -> 90
                v.matches(Regex("^[A-Za-z0-9]{8,26}$")) && v.any { it.isDigit() } -> 70
                v.length in 8..26 -> 20
                else -> 0
            }
            "model" -> when {
                v.any { it.isLetter() } && v.matches(Regex("^[A-Za-z0-9\\-]{4,20}$")) -> 60
                else -> 0
            }
            else -> 0
        }
    }

    private fun onCodesCollected(codes: List<TypedCode>) {
        if (codes.isEmpty() || paused.get()) return
        // 整箱直播：只累计、不弹框、不关闭。确认过的每批码并入累计状态，
        // 边扫边分类（SN 批 / 箱号 / 物料 / QTY），够 QTY 才自动回。
        if (boxScanMode) {
            boxState = com.anglesgirl.labelscanner.model.BoxScanClassifier.accumulate(
                boxState,
                codes.map { it.value },
                emptyList(),
            )
            updateBoxHint()
            if (boxState.isComplete) {
                beep()
                finishBoxScan()
            }
            return
        }
        val ordered = if (wantField.isNotEmpty()) {
            // 补扫模式：按目标字段的格式特征排序。
            // ⚠️ 只是**排序**：同帧所有码照样全部带回上层（采集层不取舍是硬规定）。
            codes.sortedWith(
                compareByDescending<TypedCode> { fieldScore(it.value, wantField) }
                    .thenByDescending { it.value.length }
            )
        } else {
            codes.sortedWith(
                compareByDescending<TypedCode> { IntegratedCode.isPayload(it.value) }
                    .thenByDescending { it.is2D }
                    .thenByDescending { it.value.length }
            )
        }
        // 补扫单个字段、且只有一个候选 → 直接带回，不弹确认框。
        // 用户点「扫」时已明确说了要哪个字段，画面里就一个码那就是答案 ——
        // 原来这里要多弹一次「全部使用」，是用户说的"需要的时候又很麻烦"的一部分。
        // 多候选的情况仍走下面的弹框（全量列出，由人决定），不替他选。
        if (wantField.isNotEmpty() && ordered.size == 1) {
            if (!paused.compareAndSet(false, true)) return
            runOnUiThread {
                beep()
                setResult(
                    RESULT_OK,
                    Intent().putStringArrayListExtra(
                        EXTRA_RESULT_CODES, ArrayList(ordered.map { it.value })
                    )
                )
                finish()
            }
            return
        }

        // 自动填是主力（用户明确要求省力）—— 扫到集成码就直接带回上层填箱，
        // 不再多一次"全部使用"确认点击；填错了由拆分页的候选区修正。
        // ⚠️ 仅限批量/通用场景（wantField 为空）：字段补扫要的是单一值，
        // 集成码（含逗号的整串多 SN）不该自动整个填进托盘/物料/日期/型号框，
        // 让它进单选列表由用户挑。
        val hasIntegrated = ordered.any { IntegratedCode.isPayload(it.value) }
        // 连续扫模式（拆码页多箱）：只收集成码，同屏的其它 1D 码不弹框打扰；
        // 扫到新集成码 → 自动记录、beep、继续实时扫，等用户点「完成」一次性带回。
        if (continuousMode) {
            if (hasIntegrated) {
                // 只累积集成码（含逗号的多 SN），同屏的其它 1D 码不入账
                val fresh = ordered
                    .filter { IntegratedCode.isPayload(it.value) }
                    .map { it.value }
                    .filter { it !in seenCodes }
                if (fresh.isNotEmpty()) {
                    seenCodes.addAll(fresh)
                    beep()
                    runOnUiThread { updateContinuousHint() }
                }
            }
            return
        }
        // 拆解页单扫模式：普通条码不弹确认框、不作为箱码返回；继续等待集成码。
        if (wantIntegrated && wantField.isEmpty()) {
            val integrated = ordered.filter { IntegratedCode.isPayload(it.value) }
            if (integrated.isEmpty()) {
                singleOnlyStreak = 0
                tvScanHint.text = "当前只扫到普通条码，继续对准集成码"
                return
            }
            singleOnlyStreak = 0
            if (!paused.compareAndSet(false, true)) return
            runOnUiThread {
                beep()
                setResult(RESULT_OK, Intent()
                    .putStringArrayListExtra(EXTRA_RESULT_CODES, ArrayList(integrated.map { it.value })))
                finish()
            }
            return
        }
        if (hasIntegrated && wantField.isEmpty()) {
            singleOnlyStreak = 0
            if (!paused.compareAndSet(false, true)) return
            runOnUiThread {
                beep()
                setResult(RESULT_OK, Intent()
                    .putStringArrayListExtra(EXTRA_RESULT_CODES, ArrayList(ordered.map { it.value })))
                finish()
            }
            return
        }

        // 只有单条码：**先忍几帧**再考虑弹框。
        // zxing 每 6 帧才跑一次，第一帧必然只有 ML Kit 的结果；若立刻弹框，
        // 就会在集成码还没机会出现时反复打断用户（实测症状：一直提示、只有单个条码）。
        if (++singleOnlyStreak < singleOnlyTolerance) return

        if (!paused.compareAndSet(false, true)) return
        runOnUiThread {
            beep()
            // 多候选确认：**单选列表**，默认选中排序最靠前的（最像目标字段的），
            // 点「确定」只返回选中的那一个。
            //
            // 为什么改（用户反馈）：原来只有「全部使用 / 重新扫」，点"全部使用"就把
            // 所有候选（含 OCR 垃圾行、无关码）整个带回上层 —— 字段补扫时宿主
            // forEach 逐个 setText 到同一个框，后面的覆盖前面的，最终留下排序最差的
            // 那个；SN 批量时垃圾全进列表。现在能只取想要的那一个。
            val items = ordered.mapIndexed { i, c ->
                val tag = when {
                    c.value.contains(',') || c.value.contains('，') -> "集成码"
                    c.is2D -> "二维码"
                    else -> "条码"
                }
                "${i + 1}. [$tag] ${c.value.take(70)}"
            }.toTypedArray()
            var checked = 0
            val builder = AlertDialog.Builder(this)
                .setTitle("\uD83D\uDCE6 识别到 ${codes.size} 个候选，点选要用的")
                .setSingleChoiceItems(items, 0) { _, which -> checked = which }
                .setCancelable(false)
                .setPositiveButton("确定") { _, _ ->
                    setResult(RESULT_OK, Intent()
                        .putStringArrayListExtra(EXTRA_RESULT_CODES, arrayListOf(ordered[checked].value)))
                    finish()
                }
                .setNegativeButton("重新扫") { _, _ -> singleOnlyStreak = 0; paused.set(false) }
            // 字段补扫（wantField 非空）要的是单一值，只返回选中的那个，不提供
            // 「全部使用」—— 全填会把一个框覆盖成错值。批量场景（SN 补扫等）
            // 才保留「全部使用」，一次带回全部候选。
            if (wantField.isEmpty()) {
                builder.setNeutralButton("全部使用") { _, _ ->
                    setResult(RESULT_OK, Intent()
                        .putStringArrayListExtra(EXTRA_RESULT_CODES, ArrayList(ordered.map { it.value })))
                    finish()
                }
            }
            builder.show()
        }
    }

    /**
     * zxing-cpp 强通道：ML Kit 对高密度 2D 码（集成码常见 DataMatrix）经常解不出，
     * 而旧版"入库"那条路（CaptureActivity→StaticRecognizer）是 ML Kit + zxing 双通道，
     * 所以它能读出集成码、实时扫码读不出。这里给实时路径补上同一条强通道。
     *
     * 每 N 帧抽一次（zxing 比 ML Kit 慢，不能每帧跑），在独立线程池异步执行，
     * 结果并入 ML Kit 的候选里交给上层，不阻塞预览。
     */
    private val zxingPool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "live-zxing").apply { isDaemon = true }
    }
    private val zxingBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private var zxingFrameCounter = 0

    /**
     * 多帧确认（2026-09-14 扫码优化）：
     * 同一组码**连续 2 帧命中**才上报，防单帧误读 —— 模糊/反光时 zxing 偶尔
     * 一帧解出乱码，不确认就直接填进去就是"扫出来一串垃圾"。帧率 30fps，
     * 两帧约 66ms，用户对准停稳即触发，无感。
     */
    /**
     * 多次采样确认（用户定）：同一数据在最近 5 帧里出现 3 次才算确认。
     * 小放大镜各扫描模式统一用这个，不再只凭单帧或计时定格。
     * 帧率 30fps，3 次约 0.1 秒，用户对准停稳即触发，无感。
     */
    private val recentCodeSets = ArrayDeque<Set<String>>()
    private val confirmWindowSize = 5
    private val confirmMatches = 3
    private var frameSizeLogged = false
    private var emptyStreak = 0
    /** 单字段补扫渐进解码连续失败次数（分块兜底抽稀计数，见 analyzeBitmap）。 */
    private var pickFailStreak = 0

    /** 把当前帧码集记入窗口，返回其中已确认（出现 ≥3 次）的码。 */
    private fun confirmedCodes(current: Set<String>): Set<String> {
        recentCodeSets.addLast(current)
        while (recentCodeSets.size > confirmWindowSize) recentCodeSets.removeFirst()
        val counts = recentCodeSets.flatten().groupingBy { it }.eachCount()
        return current.filter { (counts[it] ?: 0) >= confirmMatches }.toSet()
    }

    private fun resetConfirmWindow() {
        recentCodeSets.clear()
    }

    /** 同码上报冷却：确认上报后 500ms 内不重复报同一组码（持续对准时防反复弹框）。 */
    private var lastReportAt = 0L
    private val reportCooldownMs = 500L

    /** OCR 兜底延迟定格的等待时长（700ms）。条码确认已改用 3 次匹配计数，不再计时。 */
    private val pickStableMs = 700L

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** OCR 兜底的延迟定格：暂存候选 + 画面帧，1.5s 后弹（与条码稳定检测对齐）。 */
    private var pendingOcrPicks: List<Pair<String, android.graphics.Rect?>>? = null
    private var pendingOcrBmp: Bitmap? = null
    private var pendingOcrTask: Runnable? = null

    /**
     * 连续多少帧只看到单条码（没看到集成码）。
     * zxing 强通道每 6 帧才跑一次，若不等待就会在第一帧误判「没有集成码」
     * 而反复弹框 —— 用户实测到的「一直提示、实际只有单个条码」正是此因。
     */
    private var singleOnlyStreak = 0

    /** 容忍帧数：约 0.2~0.3 秒，足够 zxing 跑一到两轮。 */
    private val singleOnlyTolerance = 10

    /** zxing 补出的码（跨帧暂存，取用时清空）。 */
    private val zxingExtra = mutableListOf<String>()

    /** 本页是否是来扫集成码的。 */
    private var wantIntegrated = false

    /**
     * 实时分析：**条码 / 二维码 / 集成码一律交给 zxing-cpp**。
     *
     * 为何不用 ML Kit 扫码（用户定调）：ML Kit 扫码本就弱 —— 高密度 2D 码
     * （集成码那种 DataMatrix）解不出，却每帧都能解出旁边的 1D 条码，造成
     * "只有单个条码"的误报反复打断用户。分工应为：zxing-cpp → 所有条码类；
     * ML Kit → 只做 OCR（本页无 OCR，故不引入）。
     *
     * zxing 比 ML Kit 慢，按模式抽样：集成码困难模式每 2 帧、普通模式每 3 帧，
     * 在独立线程池异步解码，不拖住预览。
     */
    private fun analyzeFrame(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null || paused.get()) {
            imageProxy.close()
            return
        }
        // 必须先取到 bitmap 再 close，否则拿不到像素
        val bmp = runCatching { imageProxy.toBitmap() }.getOrNull()
        // 分析帧是传感器原始方向；预览会自动转正。定格点选要和人眼看到的一致，
        // 必须按 rotationDegrees 旋转画面并同步变换坐标（2026-09-17 用户反馈"定格画面转了"）
        val rot = imageProxy.imageInfo.rotationDegrees
        imageProxy.close()
        if (bmp != null) {
            // 实际分析帧尺寸只记一次（核验 CameraX 有没有把分辨率降档）
            if (!frameSizeLogged) {
                frameSizeLogged = true
                android.util.Log.i("LiveScan", "analysis frame ${bmp.width}x${bmp.height} rot=$rot")
                if (Diag.enabled) Diag.event("analysis_frame", mapOf("w" to bmp.width, "h" to bmp.height, "rot" to rot))
            }
            analyzeBitmap(bmp, rot)
        }
    }

    /**
     * 帧分析核心（CameraX 与 USB 摄像头共用同一套）：
     * 帧调度 → zxing 解码 → 多帧确认 → 定格点选 / 结果带回。
     * USB Controller 按预览帧更新喂帧，busy 时自然跳过。
     */
    private fun analyzeBitmap(bmp: Bitmap, rotationDegrees: Int = 0) {
        // analyzeBitmap 接管输入位图；被跳过的帧也必须释放，避免 USB 连续帧累积。
        if (paused.get()) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        // 整箱直播：ML Kit 并行引擎与 zxing 同时跑（独立 busy，互不阻塞），
        // 结果并入同一累计。放在 zxing busy 门之前，zxing 忙时 ML Kit 照跑。
        if (boxScanMode || boardScanMode) maybeRunBoxMlkit(bmp, rotationDegrees, cameraGeneration)
        // 整箱 OCR 同样放在 zxing busy 门之前：分块解码一帧数秒，挂在解码线程里
        // OCR 轮次被饿死，QTY 迟迟不定（2026-12-22 真机 9 PCS 等很久）。
        if (boxScanMode || boardScanMode) maybeRunBoxOcr(bmp, cameraGeneration)
        // 帧调度：**每帧都尝试**（busy 时自然跳过当前帧）。原来集成码困难模式每 2 帧
        // 才跑一次、又是 3x 放大慢解码，用户体感"扫很久"；配合渐进解码（1x→2x→3x）
        // 常见情况毫秒级命中，等于把帧率翻倍又让单帧变快。
        if (!zxingBusy.compareAndSet(false, true)) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        val generation = cameraGeneration
        zxingPool.execute {
            try {
                if (generation != cameraGeneration) return@execute
                // 整箱直播分阶段解码（2026-12-23 CPJ3000 真机扫得吃力、6/8 半天
                // 不齐；昨天 TL 型标签同模式却快）：旧路每帧整帧+11 块分块全跑完
                // 才上报，4K 帧分块放大到 6144，单帧数秒，busy 期间新帧全丢，
                // 漏的码等不到被处理的清晰帧。离线模拟验证：整帧原尺寸+缩到
                // 1920 宽并集即 8/8 全齐（约 0.5 秒），分块全跑约 11 秒。
                // 新路：整帧 1x → 缩 1920 → 缩 1280，每阶段解完立即上报新码、
                // SN 够 QTY 立即停；仍不够才分块补漏（限 2560、每帧轮转 4 块、
                // 逐块上报）。整帧三阶段全灭（TL-410X 型）时分块全跑不抽稀。
                if (boxScanMode) {
                    val acc = linkedSetOf<String>()
                    fun report(codes: List<String>) {
                        acc.addAll(codes)
                        val fresh = codes.distinct().filter {
                            synchronized(boxReportedCodes) { boxReportedCodes.add(it) }
                        }
                        if (fresh.isNotEmpty()) {
                            if (Diag.enabled) {
                                Diag.event("scan_zxing_box", mapOf(
                                    "found" to fresh.size,
                                    "all" to fresh.joinToString(" | ").take(260),
                                ))
                            }
                            runOnUiThread {
                                if (generation == cameraGeneration && activityResumed) {
                                    onCodesCollected(fresh.map { TypedCode(it, false, 0) })
                                }
                            }
                        }
                    }
                    fun enough(): Boolean {
                        val qty = boxState.qty
                        if (qty <= 0) return false
                        val all = synchronized(boxReportedCodes) { boxReportedCodes.toList() }
                        val s = com.anglesgirl.labelscanner.model.BoxScanClassifier.accumulate(
                            com.anglesgirl.labelscanner.model.BoxScanState(qty = qty),
                            all, emptyList(),
                        )
                        return s.serialNumbers.size >= qty
                    }
                    report(ZxingDecoder.decode(bmp, 1f))
                    // 柔化阶段（2026-12-23 CPJ3000 涨墨标签半分钟 2-3/8）：
                    // 黑条偏粗窄白缝被吃，缩图/分块都救不回，柔化拉回条宽比
                    // 后 8/8（见 ZxingDecoder.decodeSoftened 离线实测）。
                    if (!enough()) {
                        report(ZxingDecoder.decodeSoftened(bmp))
                    }
                    if (!enough() && bmp.width > 2200) {
                        report(ZxingDecoder.decodeDownscaled(bmp, 1920))
                    }
                    if (!enough() && bmp.width > 1500) {
                        report(ZxingDecoder.decodeDownscaled(bmp, 1280))
                    }
                    if (!enough()) {
                        val budget = if (acc.isEmpty()) ZxingDecoder.tileCount else 4
                        boxTileCursor = ZxingDecoder.decodeTiledStaged(
                            bmp, boxTileCursor, budget,
                            onCodes = { report(it) },
                            stopWhen = { enough() },
                        )
                    }
                    return@execute
                }
                // 放大倍数按模式区分（见 ZxingDecoder.decode 的注释）：
                // 普通模式用 1x —— 分析帧已是 1920×1080，一维条码像素充足；放大 3x
                // 到 5760×3240 会让单次解码 1~3 秒（实测"要举很久"就是这个原因），
                // 而且托盘标签的塑料膜反光会被一起放大、反而更难解。
                // 集成码模式用**渐进解码**（1x→2x→3x 逐级，命中即返回）：
                // 用户对准后码在画面里通常占足够像素，1x 毫秒级解出；只有码很小
                // 才逐级放大兜底，不再一刀切 3x 慢通道（2026-09-14 用户反馈拆码扫码慢）。
                // 补扫（pickMode）用**带位置渐进解码**（1x→2x→3x）：定格后要把每个码
                // 框出来供点选，只有值没有位置框就没法标记；部分小码 1x 解不出、
                // 微信却能扫（2026-09-28 用户反馈），逐级放大后解出并框位正确。
                // USB 内窥镜分辨率低（640x480）：1D 码直接 1x，2D 码走渐进放大兜底。
                val found = when {
                    // pickMode 也要分块兜底（2026-12-19 TL-410X：整帧 1/2/3x 全灭、
                    // 四分块 3x 能解；此前只有普通模式走 decodeTiled，点选模式扫不出）
                    pickMode -> {
                        val progressive = ZxingDecoder.decodeWithPositionsProgressive(bmp)
                        when {
                            progressive.isNotEmpty() -> {
                                pickFailStreak = 0
                                progressive
                            }
                            // 单字段补扫分块兜底抽稀（2026-12-21 托盘慢）：分块一轮
                            // 11 次解码，失败帧每帧全跑会把帧周期拖到秒级，确认
                            // 窗口迟迟凑不齐。单字段每 6 次失败才跑一轮分块；
                            // 批量 SN（wantField 空）密集码靠分块，保持每帧跑。
                            wantField.isEmpty() || ++pickFailStreak % 6 == 0 ->
                                ZxingDecoder.decodeTiledWithPositions(bmp)
                            else -> emptyList()
                        }
                    }
                    // 集成码多码场景用并集解码（2026-10-01）："任一尺度解出即返回"的
                    // progressive 会在 1x 解出部分码后提前返回，小码永远没机会；
                    // 并集 1x/2x/3x 全跑，小码在高倍率被解出后并入结果。
                    // 但并集每帧全跑 7 遍（原图 1x/2x/3x + 增强 1x/2x + 二值 1x/2x），
                    // 集成码（PDF417）1x 解出后仍要跑完剩下 6 遍 —— 单帧数秒，
                    // 用户体感"举着扫很久"（2026-11-17 奔图 DO-910YMC 标签实测：
                    // 扫码枪 1 秒，App 数秒）。集成码模式只收集成码 payload
                    // （SplitCodeActivity 按 IntegratedCode::isPayload 过滤），
                    // 一旦解出集成码就够数早停；没解出时全跑，与并集结果相同。
                    wantIntegrated -> ZxingDecoder.decodeUnionUntil(bmp) { codes ->
                        codes.any { IntegratedCode.isPayload(it) }
                    }.ifEmpty { ZxingDecoder.decodeTiled(bmp) }.map { it to null }
                    // 整箱直播走上面的分阶段解码（整帧→缩图→分块补漏，逐阶段
                    // 上报），不进这个 when。
                    // 整板直播要位置做按台关联：渐进 + 分块并集（同值不同位置都保留，
                    // 每台标签上都有自己的物料码，distinct 按值会把别台的候选吞掉）。
                    // 分块一轮 11 次解码每帧全跑会抢光 CPU，OCR 轮次被拖慢、
                    // 日期迟迟不定（2026-12-22 真机整板日期等很久，单台 <3 秒）；
                    // SN 跨帧累计不怕单帧不全，分块抽稀到每 4 帧一轮（渐进
                    // 全空时立即补分块），把 CPU 让给 OCR 日期通道。
                    boardScanMode -> {
                        val progressive = ZxingDecoder.decodeWithPositionsProgressive(bmp)
                        if (progressive.isEmpty() || ++boardZxingFrame % 4 == 0) {
                            progressive + ZxingDecoder.decodeTiledWithPositions(bmp)
                        } else progressive
                    }
                    else -> ZxingDecoder.decode(bmp, 1f).ifEmpty { ZxingDecoder.decodeTiled(bmp) }.map { it to null }
                }
                if (generation != cameraGeneration) return@execute
                if (found.isNotEmpty()) {
                    emptyStreak = 0
                    if (Diag.enabled) {
                        Diag.event("scan_zxing", mapOf(
                            "mode" to if (wantIntegrated) "integrated" else if (pickMode) "pick" else "plain",
                            "found" to found.size,
                            "all" to found.joinToString(" | ") { it.first }.take(260),
                        ))
                    }
                    if (pickMode) {
                        // 条码优先：zxing 解出码时取消 OCR 延迟弹框（防两条路都弹）
                        cancelPendingOcr()
                        // 多次采样确认（用户定）：当前帧的码全部在最近 5 帧里各出现
                        // 3 次才定格点选；否则继续采样。手晃瞬时丢码不清空窗口，
                        // 连续无码才清空重计。
                        val current = found.map { it.first }.toSet()
                        val confirmed = confirmedCodes(current)
                        if (confirmed.size == current.size && current.isNotEmpty()) {
                            resetConfirmWindow()
                            // 定格时用并集重解当前帧（2026-10-01）：直播流里每帧跑的是
                            // progressive（快，但 1x 解出部分码就提前返回），定格这一刻
                            // 用 1x/2x/3x 并集把漏掉的小码补回来，框位与定格画面严格对应。
                            val frozenFrame = runCatching {
                                bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
                            }.getOrNull()
                            if (frozenFrame != null) {
                                runOnUiThread {
                                    if (generation == cameraGeneration && activityResumed)
                                        freezeForUnionDecode(frozenFrame, found, rotationDegrees)
                                    else frozenFrame.recycle()
                                }
                            }
                        }
                    } else {
                        val typed = found.map { (v, _) ->
                            val integ = IntegratedCode.isPayload(v)
                            TypedCode(v, integ, 0)
                        }.distinctBy { it.value }
                        // 多帧确认 + 冷却：**同一码在最近 5 帧里出现 3 次即确认**
                        // （用户定；原来是两帧有交集即上报，手持微抖导致一帧漏解
                        // 某个码、码集变来变去，就永远确认不了）。上报后 500ms
                        // 冷却期内不重复报同一组。码集完全变化则重新累计。
                        val cur = typed.map { it.value }.toSet()
                        if (boardScanMode) {
                            // 整板不走 3/5 确认（与整箱同理）；每帧带位置并入按台
                            // 关联投票，重复帧正是投票来源，不做新码过滤。
                            val positioned = found.map { (v, r) ->
                                com.anglesgirl.labelscanner.model.PositionedValue(
                                    v,
                                    r?.centerX()?.toFloat() ?: bmp.width / 2f,
                                    r?.centerY()?.toFloat() ?: bmp.height / 2f,
                                )
                            }
                            val fw = bmp.width; val fh = bmp.height
                            runOnUiThread {
                                if (generation == cameraGeneration && activityResumed) {
                                    noteBoardNewSns(positioned, fw, fh, withFocus = true)
                                    boardState = com.anglesgirl.labelscanner.model.BoardScanClassifier
                                        .accumulateFrame(
                                            boardState, positioned, emptyList(), fw, fh,
                                            android.os.SystemClock.elapsedRealtime(),
                                        )
                                    updateBoardHint()
                                }
                            }
                            return@execute
                        }
                        if (boxScanMode) {
                            // 整箱直播不走 3/5 多帧确认：密集 SN 每帧解出的子集都
                            // 不一样，偶发解出的码凑不齐 3 次就被过滤（真机只累计
                            // 到 5/10）。Code128 自带校验位，解出即可信；分类层按
                            // 物料前缀/聚类/CA 箱号规则收，跨帧去重累计。只上报
                            // 没报过的新码，避免每帧刷 UI。
                            val fresh = typed.filter {
                                synchronized(boxReportedCodes) { boxReportedCodes.add(it.value) }
                            }
                            if (fresh.isNotEmpty()) {
                                runOnUiThread {
                                    if (generation == cameraGeneration && activityResumed) onCodesCollected(fresh)
                                }
                            }
                            return@execute
                        }
                        val now = android.os.SystemClock.elapsedRealtime()
                        val confirmed = confirmedCodes(cur)
                        if (confirmed.isNotEmpty() && now - lastReportAt >= reportCooldownMs) {
                            lastReportAt = now
                            resetConfirmWindow()
                            val toReport = typed.filter { it.value in confirmed }
                            runOnUiThread { if (generation == cameraGeneration && activityResumed) onCodesCollected(toReport) }
                        }
                    }
                } else {
                    // 当前帧无码：连续 3 帧无码才清空确认窗口。密集码解码慢、
                    // 处理帧稀疏，单帧漏解就清窗会让 3/5 确认永远凑不齐
                    // （2026-12-19 TL-410X 扫不出嫌疑之一）。
                    if (++emptyStreak >= 3) resetConfirmWindow()
                    // ⭐ 无条码 → 累计轮数，达到阈值启用 OCR 兜底。
                    // 用户原则："有条码的优先识别条码；没有条码的，就用 OCR 补。"
                    // 型号字段天然没有条码（用户明确指出），所以它的阈值取得更短。
                    // 有条码时**一次都不跑 OCR** —— 既保住条码的准确率，也不拖慢正常扫码。
                    // 集成码模式例外：集成码是 2D 码（DataMatrix/PDF417），OCR 读不出，
                    // 跑了只会拿文本行凑数当候选，纯属噪音，直接跳过。
                    // 整箱直播不走这条：它自带节流 OCR（maybeRunBoxOcr），无码时也照跑。
                    if (!boxScanMode && !boardScanMode) {
                        if (wantIntegrated) {
                            zxingBusy.set(false)
                            return@execute
                        }
                        noCodeStreak += 1
                        if (noCodeStreak >= ocrAfterRounds()) {
                            noCodeStreak = 0
                            val ocrFrame = runCatching {
                                bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
                            }.getOrNull()
                            if (ocrFrame != null) runOcrFallback(ocrFrame, rotationDegrees, generation)
                        }
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("LiveScan", "zxing 解码失败", t)
            } finally {
                zxingBusy.set(false)
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    /** OCR 兜底延迟定格：1.5s 后弹（与条码稳定检测一致），期间可被条码取消。 */
    private fun scheduleOcrPick(picks: List<Pair<String, android.graphics.Rect?>>, bmp: Bitmap, rotationDegrees: Int = 0) {
        pendingOcrTask?.let { mainHandler.removeCallbacks(it) }
        pendingOcrBmp?.let { if (!it.isRecycled) it.recycle() }
        pendingOcrPicks = picks
        pendingOcrBmp = runCatching { bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false) }.getOrNull()
        val task = Runnable {
            val p = pendingOcrPicks
            val b = pendingOcrBmp
            pendingOcrPicks = null
            pendingOcrBmp = null
            pendingOcrTask = null
            if (p != null && b != null && !paused.get()) {
                freezeAndShow(b, p, rotationDegrees)
            } else if (b != null && !b.isRecycled) {
                b.recycle()
            }
        }
        pendingOcrTask = task
        mainHandler.postDelayed(task, pickStableMs)
    }

    /** 取消 OCR 延迟弹框（zxing 解出条码时调用，条码优先）。 */
    private fun cancelPendingOcr() {
        pendingOcrTask?.let { mainHandler.removeCallbacks(it) }
        pendingOcrTask = null
        pendingOcrPicks = null
        pendingOcrBmp?.let { if (!it.isRecycled) it.recycle() }
        pendingOcrBmp = null
    }

    /**
     * 定格 + 并集重解（2026-10-01 用户反馈"10 个码只出 6-7 个"）：
     * 稳定性检测仍用直播流每帧的渐进解码（快），但定格这一刻用
     * [ZxingDecoder.decodeWithPositionsUnion]（1x/2x/3x 全跑取并集）重解当前帧 ——
     * 小码在 2x/3x 被解出后并入，框位与定格画面严格对应。
     * 解码在后台跑，画面先定格并提示"识别中"，不卡预览线程。
     *
     * @param fallback progressive 已解出的（值, 框），万一并集意外为空时兜底用。
     */
    private fun freezeForUnionDecode(
        bmp: Bitmap,
        fallback: List<Pair<String, android.graphics.Rect?>>,
        rotationDegrees: Int = 0,
    ) {
        if (paused.get() || !paused.compareAndSet(false, true)) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        val rot = rotationDegrees % 360
        val displayBmp = if (rot == 0) bmp else rotateBitmap(bmp, rot)
        // 先定格画面 + 提示，后台跑并集解码
        ivSnapshot.setImageBitmap(displayBmp)
        ivSnapshot.visibility = android.view.View.VISIBLE
        pickOverlay.setSourceSize(displayBmp.width, displayBmp.height)
        pickOverlay.setItems(emptyList())
        pickOverlay.setPicked(pickedBoxes)
        tvPickInfo.text = "画面已定格，正在识别全部条码…"
        llPickBar.visibility = android.view.View.VISIBLE
        beep()
        zxingPool.execute {
            // 单字段补扫不定格并集重解（2026-12-21 托盘慢）：并集 1x/2x/3x+
            // 增强共 7 遍解码，单字段只要一个值，progressive 已解出的框够用，
            // 跳过并集直接用 fallback，定格即出框。批量 SN 保留并集补小码。
            val union = if (wantField.isNotEmpty()) {
                emptyList()
            } else {
                ZxingDecoder.decodeWithPositionsUnion(displayBmp)
                    .map { (v, r) -> BarcodePickOverlay.Pickable(v, r) }
            }
            // 兜底（理论上走不到：并集 ⊇ progressive 的结果）：用 progressive 的框，
            // 注意坐标系是未旋转的 bmp，要同步变换到 displayBmp。
            val items = if (union.isNotEmpty()) union else fallback.mapNotNull { (v, r) ->
                r?.let {
                    val rr = if (rot == 0) it else rotateRect(it, rot, bmp.width, bmp.height)
                    BarcodePickOverlay.Pickable(v, rr)
                }
            }.distinctBy { it.value }
            runOnUiThread {
                if (isFinishing || isDestroyed || !paused.get()) return@runOnUiThread
                showFrozenPicks(displayBmp, items)
                // 定格后补 OCR（与原 freezeAndShow 一致）：同屏印字也框出来点选
                runOcrOnFrame(displayBmp)
            }
        }
    }

    /**
     * 点选候选按阅读顺序排（2026-10-01 用户反馈"点选页排序混乱"）：
     * 先上后下、再左到右。行分组容差 = 平均框高的一半，防同一行轻微错位被拆散。
     */
    private fun sortPicksSpatial(items: List<BarcodePickOverlay.Pickable>): List<BarcodePickOverlay.Pickable> {
        if (items.size < 2) return items
        val avgH = items.map { it.box.height().coerceAtLeast(1) }.average()
        val tol = (avgH * 0.5).coerceAtLeast(1.0)
        return items.sortedWith(
            compareBy<BarcodePickOverlay.Pickable> { (it.box.centerY() / tol).toInt() }
                .thenBy { it.box.centerX() }
        )
    }

    /**
     * 定格画面 + 候选框展示（条码并集 / OCR 两路共用）。
     * items 在这里统一按阅读顺序排好，绘制层只负责"小框压大框"的层叠。
     */
    private fun showFrozenPicks(
        displayBmp: Bitmap,
        items: List<BarcodePickOverlay.Pickable>,
    ) {
        currentPickItems = sortPicksSpatial(items)
        ivSnapshot.setImageBitmap(displayBmp)
        ivSnapshot.visibility = android.view.View.VISIBLE
        pickOverlay.setSourceSize(displayBmp.width, displayBmp.height)
        pickOverlay.setItems(currentPickItems)
        pickOverlay.setPicked(pickedBoxes)
        beep()
        updatePickBar()
    }

    /**
     * 定格 + 标记：把这一帧固定显示，识别到的内容画框，用户在这张静止画面上点选。
     *
     * 为什么必须定格：实时预览里码在移动，手指点下去时码已移开，必然点错
     * （布局里 ivSnapshot 的注释也是这个原因）。
     *
     * @param bmp 当前帧（zxing 分析帧 / OCR 用同一帧，坐标一致；**传感器原始方向**）
     * @param pickables (值, 图像坐标外接框) —— 条码来自 decodeWithPositions，
     *                  OCR 文字来自 ML Kit 的 boundingBox
     * @param rotationDegrees 传感器→竖屏显示需要的旋转角（90/180/270）。
     *                        预览自动转正，定格图必须同样转正，否则画面方向与
     *                        人眼看到的预览不一致（"定格画面转了"）。
     *                        旋转后所有点选框坐标同步变换。
     */
    private fun freezeAndShow(
        bmp: Bitmap,
        pickables: List<Pair<String, android.graphics.Rect?>>,
        rotationDegrees: Int = 0,
    ) {
        if (paused.get() || !paused.compareAndSet(false, true)) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        val rot = rotationDegrees % 360
        val displayBmp = if (rot == 0) bmp else rotateBitmap(bmp, rot)
        val items = pickables
            .mapNotNull { (v, r) ->
                r?.let {
                    BarcodePickOverlay.Pickable(v, if (rot == 0) it else rotateRect(it, rot, bmp.width, bmp.height))
                }
            }
            .distinctBy { it.value }
        if (items.isEmpty()) {
            // 只有值没有位置框（理论上不应发生）：不定格，继续实时扫
            if (!displayBmp.isRecycled) displayBmp.recycle()
            paused.set(false)
            return
        }
        showFrozenPicks(displayBmp, items)
        // ⭐ 定格后补 OCR：同屏的印字（型号等无码字段）也框出来点选。
        // 2026-09-28 用户反馈"条码出现的时候 OCR 好像会罢工"——此前有条码时
        // OCR 一次都不跑（条码优先原则），定格画面里文字就永远没有框可选。
        // 定格后画面静止，补跑一次 OCR 把文字行并入候选框，条码 + 文字同屏可点。
        runOcrOnFrame(displayBmp)
    }

    /**
     * 定格帧 OCR：识别画面里的印字并画框，并入定格候选（条码优先、文字补充）。
     *
     * 输入是已旋转的定格帧（displayBmp），ML Kit 返回的文字框直接就是显示坐标，
     * 无需再变换。结果回来时若已重扫/退出则丢弃。
     */
    private fun runOcrOnFrame(bmp: Bitmap) {
        if (!ocrBusy.compareAndSet(false, true)) return
        ocrRecognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { text ->
                ocrBusy.set(false)
                if (isFinishing || isDestroyed || !paused.get()) return@addOnSuccessListener
                val extra = buildOcrPicks(text)
                    .map { (v, r) -> BarcodePickOverlay.Pickable(v, r) }
                    .filter { it.value !in currentPickItems.map { p -> p.value } }
                if (extra.isEmpty()) return@addOnSuccessListener
                // OCR 候选并入后整体按阅读顺序重排（2026-10-01）：原来直接追加到末尾，
                // 追加的框画在最上层压住条码框，且顺序中途跳变。重排后稳定。
                currentPickItems = sortPicksSpatial(currentPickItems + extra)
                pickOverlay.setItems(currentPickItems)
            }
            .addOnFailureListener { e ->
                ocrBusy.set(false)
                android.util.Log.w(TAG, "定格帧 OCR 失败: ${e.message}")
            }
    }

    /** 按传感器旋转角转正画面（预览方向）。 */
    private fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        val m = android.graphics.Matrix()
        m.postRotate(degrees.toFloat())
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    /** 点选框坐标随画面旋转同步变换（新坐标系）。 */
    private fun rotateRect(r: android.graphics.Rect, degrees: Int, w: Int, h: Int): android.graphics.Rect =
        when (degrees) {
            90 -> android.graphics.Rect(r.top, w - r.right, r.bottom, w - r.left)
            180 -> android.graphics.Rect(w - r.right, h - r.bottom, w - r.left, h - r.top)
            270 -> android.graphics.Rect(h - r.bottom, r.left, h - r.top, r.right)
            else -> r
        }

    /** 点画面上某个框：选中/取消。字段补扫填单值框 → 单选（点新替旧）。 */
    private fun togglePick(code: String) {
        if (pickedBoxes.contains(code)) {
            pickedBoxes.remove(code)
        } else {
            if (wantField.isNotEmpty()) pickedBoxes.clear()   // 单选：换选即替换
            pickedBoxes.add(code)
        }
        beep()
        pickOverlay.setPicked(pickedBoxes)
        updatePickBar()
    }

    /** 只把用户点选的内容返回给调用方（绝不一把全填）。 */
    private fun confirmPicks() {
        if (pickedBoxes.isEmpty()) {
            Toast.makeText(this, "还没选任何内容：点画面上的框选择", Toast.LENGTH_SHORT).show()
            return
        }
        beep()
        setResult(
            RESULT_OK,
            Intent().putStringArrayListExtra(EXTRA_RESULT_CODES, ArrayList(pickedBoxes)),
        )
        finish()
    }

    private fun resumeLiveScan() {
        cancelPendingOcr()
        resetConfirmWindow()   // 重扫后重新累计确认
        currentPickItems = emptyList()
        ivSnapshot.visibility = android.view.View.GONE
        ivSnapshot.setImageBitmap(null)
        pickOverlay.setItems(emptyList())
        pickedBoxes.clear()
        pickOverlay.setPicked(pickedBoxes)
        updatePickBar()
        paused.set(false)
    }

    /** 已选内容栏：字段补扫显示单值；批量/拆码显示数量与内容。 */
    private fun updatePickBar() {
        tvPickInfo.text = when {
            pickedBoxes.isEmpty() ->
                "识别到内容已定格：点画面上的框选择要填的，再点下方按钮"
            wantField.isNotEmpty() && pickedBoxes.size == 1 ->
                "已选：${pickedBoxes.first().take(24)}（点其他框可替换）"
            wantField.isNotEmpty() ->
                "已选 ${pickedBoxes.size} 项（字段补扫单选，请只留一个）"
            else ->
                "已选 ${pickedBoxes.size} 项：" + pickedBoxes.joinToString("、") { it.take(18) }
        }
    }


    /** SN 批量补扫：同帧返回全部条码，已有 SN 不重复加入。 */


    private fun onBarcodesDetected(values: List<String>) {
        val newCodes = values.filterNot(initialCodes::contains).distinct()
        if (newCodes.isEmpty() || !paused.compareAndSet(false, true)) return

        runOnUiThread {
            beep()
            val collectedCount = initialCodes.size + newCodes.size
            val countHint = if (expectedCount > 0) "\n已收集 $collectedCount/$expectedCount 个" else ""
            AlertDialog.Builder(this)
                .setTitle("\uD83D\uDCE6 扫码结果")
                .setMessage("本次识别 ${newCodes.size} 个条码：\n${newCodes.joinToString("\n")}$countHint\n\n确认加入序列号吗？")
                .setCancelable(false)
                .setPositiveButton("确定") { _, _ ->
                    setResult(RESULT_OK, Intent().putStringArrayListExtra(EXTRA_RESULT_CODES, ArrayList(newCodes)))
                    finish()
                }
                .setNegativeButton("取消") { _, _ -> paused.set(false) }
                .setOnDismissListener { paused.set(false) }
                .show()
        }
    }

    /** 整箱直播顶部提示：物料 · SN n/m · 箱号；没读到 QTY 时说明手动完成。 */
    private fun updateBoxHint() {
        val s = boxState
        val snPart = when {
            s.targetKnown && s.serialNumbers.size < s.qty ->
                "序列号 ${s.serialNumbers.size}/${s.qty}，还差 ${s.qty - s.serialNumbers.size} 个，继续扫"
            s.targetKnown -> "序列号 ${s.serialNumbers.size}/${s.qty} 已够"
            else -> "序列号 ${s.serialNumbers.size} 个（未读到 QTY，点完成结束）"
        }
        val boxPart = if (s.boxCode.isNotBlank()) " · 箱号 ${s.boxCode}" else " · 箱号未扫到"
        val matPart = if (s.materialCode.isNotBlank()) "物料 ${s.materialCode} · " else ""
        tvScanHint.text = "$matPart$snPart$boxPart"
    }

    /** 整箱直播结束：有累计内容就带回（SN 列表 + 箱号/物料/日期/QTY），空手 = 取消。 */
    private fun finishBoxScan() {
        val s = boxState
        if (s.serialNumbers.isEmpty() && s.boxCode.isBlank() && s.materialCode.isBlank()) {
            finish()
            return
        }
        beep()
        setResult(
            RESULT_OK,
            Intent()
                .putStringArrayListExtra(EXTRA_RESULT_CODES, ArrayList(s.serialNumbers))
                .putExtra(EXTRA_BOX_CODE, s.boxCode)
                .putExtra(EXTRA_BOX_MATERIAL, s.materialCode)
                .putExtra(EXTRA_BOX_SECOND_MATERIAL, s.secondMaterialCode)
                .putExtra(EXTRA_BOX_DATE, s.productionDate)
                .putExtra(EXTRA_BOX_QTY, s.qty)
                .putExtra(EXTRA_BOX_EAN69, s.ean69)
                .putExtra(EXTRA_BOX_MODEL, s.model),
        )
        finish()
    }

    /** 整板直播顶部提示：台数 · 已齐 · 待确认 · 稳定时长（无新进展秒数）。 */
    private fun updateBoardHint() {
        val s = boardState
        val stableSec = if (s.lastProgressAt > 0)
            (android.os.SystemClock.elapsedRealtime() - s.lastProgressAt) / 1000 else 0
        tvScanHint.text = "已扫 ${s.units.size} 台 · 物料日期已齐 ${s.completeCount} 台" +
            (if (s.weakDateCount > 0)
                " · 日期待核 ${s.weakDateCount} 台（共识 ${s.boardDateCount}/一票 ${s.singleDateCount}，黄标）"
             else "") +
            (if (s.pendingCount > 0) " · 待确认 ${s.pendingCount} 台（靠近该台标签再扫）" else "") +
            (if (s.units.isNotEmpty() && stableSec >= 3) " · 已稳定 ${stableSec} 秒，扫完点完成" else " · 继续移动扫完整板")
    }

    /** 整板直播结束：每台一条带回（字段可空/待确认，宿主列表里人工补），空手 = 取消。 */
    private fun finishBoardScan() {
        val units = boardState.units
        if (units.isEmpty()) {
            finish()
            return
        }
        beep()
        setResult(
            RESULT_OK,
            Intent().putStringArrayListExtra(
                EXTRA_BOARD_UNITS,
                ArrayList(units.map {
                    listOf(
                        it.sn, it.materialCode, it.productionDate, it.ean69, it.model,
                        it.pendingFields.joinToString(","),
                        it.dateSource,
                    ).joinToString("\t")
                }),
            ),
        )
        finish()
    }

    /**
     * 整箱直播的节流 OCR：最多每 400ms 跑一次，读 QTY / SAP / 日期。
     * QTY/物料/日期/型号都定下后停跑，把 CPU 让给条码分块解码。
     * 与 runOcrFallback 的区别：那条是"无码才跑"的兜底；这里有码也要跑，
     * 因为 QTY/SAP/日期只在印字里，不在条码里。结果直接并入累计状态，
     * 不经过 onCodesCollected（OCR 行不是条码，不能进条码集合）。
     * 旋转处理与现有 OCR 兜底一致（InputImage 传 0）。
     */
    private fun maybeRunBoxOcr(bmp: Bitmap, generation: Int) {
        val s = boxState
        // 整板没有"全定下就停"：新台随时入画，OCR 必须一直跑。
        if (!boardScanMode && s.qty > 0 && s.materialCode.isNotEmpty() &&
            s.productionDate.isNotEmpty() && s.model.isNotEmpty()
        ) return
        val now = android.os.SystemClock.elapsedRealtime()
        // 整板日期全靠 OCR，节流 250ms（整箱 400ms 够 QTY 用）；实际轮次
        // 还受 boxOcrBusy 门控，OCR 本身慢时自然排队不叠加。
        if (now - boxLastOcrAt < if (boardScanMode) 250L else 400L) return
        if (!boxOcrBusy.compareAndSet(false, true)) return
        boxLastOcrAt = now
        // 整板新 SN 窗口：优先裁队首未齐台周围 60% 区域 OCR，印字像素
        // 占比大、单轮快；坐标偏移回全帧系再做按台关联。台齐了/窗口
        // 过期（6 秒）出队。无焦点时全帧 OCR（共识票池靠它）。
        val focus = if (!boardScanMode) null else synchronized(boardFocusQueue) {
            // 强证据齐了才出队；一票/共识弱日期不封口——留队等后续实测
            // 推翻或坐实，但排在未齐台之后，不挡新台提速（vc66）。
            boardFocusQueue.removeAll { f ->
                val u = boardState.units.firstOrNull { it.sn == f.sn }
                now - f.at > 6000L || (u?.isComplete == true && !u.dateWeak)
            }
            boardFocusQueue.firstOrNull { f ->
                boardState.units.firstOrNull { it.sn == f.sn }?.isComplete != true
            } ?: boardFocusQueue.firstOrNull()
        }
        var cropLeft = 0; var cropTop = 0; var cropW = bmp.width; var cropH = bmp.height
        if (focus != null) {
            cropW = (bmp.width * 0.6f).toInt().coerceAtLeast(1)
            cropH = (bmp.height * 0.6f).toInt().coerceAtLeast(1)
            cropLeft = (focus.nx * bmp.width - cropW / 2).toInt()
                .coerceIn(0, (bmp.width - cropW).coerceAtLeast(0))
            cropTop = (focus.ny * bmp.height - cropH / 2).toInt()
                .coerceIn(0, (bmp.height - cropH).coerceAtLeast(0))
        }
        val fullW = bmp.width; val fullH = bmp.height
        val ocrBmp = runCatching {
            val copy = if (focus != null) {
                Bitmap.createBitmap(bmp, cropLeft, cropTop, cropW, cropH)
            } else {
                bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
            }
            when {
                smallLabelMode ->
                    com.anglesgirl.labelscanner.camera.ImageEnhance.upscale2x(copy).also {
                        if (it !== copy && !copy.isRecycled) copy.recycle()
                    }
                // 分析帧 4K 直接 OCR 又慢又费电；整箱印字（QTY/SAP/日期）字大，
                // 缩到 1920 宽足够。整板一画面十几台、日期印字小，缩一半
                // 线性尺寸就读不出（单台标签占满画面所以 <3 秒出日期），
                // 整板保留 2560 宽换日期可读性。
                copy.width > if (boardScanMode) 2560 else 1920 -> {
                    val cap = if (boardScanMode) 2560 else 1920
                    val h = (copy.height * cap.toFloat() / copy.width).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(copy, cap, h, true).also {
                        if (it !== copy && !copy.isRecycled) copy.recycle()
                    }
                }
                else -> copy
            }
        }.getOrNull()
        if (ocrBmp == null) {
            boxOcrBusy.set(false)
            return
        }
        runCatching { ocrRecognizer.process(InputImage.fromBitmap(ocrBmp, 0)) }
            .onSuccess { task ->
                task
                    .addOnSuccessListener { text ->
                        boxOcrBusy.set(false)
                        if (generation != cameraGeneration || !activityResumed || paused.get()) return@addOnSuccessListener
                        val rawLines = text.textBlocks.flatMap { it.lines }
                        val lines = rawLines.map { it.text.trim() }.filter { it.isNotEmpty() }
                        if (lines.isEmpty()) return@addOnSuccessListener
                        // 累计状态只在主线程改：条码分支（onCodesCollected）也在主线程，
                        // 避免两路 read-modify-write 互相覆盖丢数据。
                        runOnUiThread {
                            if (boardScanMode) {
                                // OCR 行带位置：同帧 SN 人读行当锚点，日期/型号行就近关联。
                                // ocrBmp 可能被缩到 1920 宽，坐标按 ocrBmp 尺寸归一即可
                                // （关联只看相对距离）。
                                // 焦点裁剪时坐标偏移回全帧系（缩放比按裁剪宽算）。
                                val scale = ocrBmp.width.toFloat() / cropW.coerceAtLeast(1)
                                val positioned = rawLines.mapNotNull { l ->
                                    val t = l.text.trim()
                                    val box = l.boundingBox ?: return@mapNotNull null
                                    if (t.isEmpty()) null else
                                        com.anglesgirl.labelscanner.model.PositionedValue(
                                            t,
                                            box.centerX() + cropLeft * scale,
                                            box.centerY() + cropTop * scale,
                                        )
                                }
                                boardState = com.anglesgirl.labelscanner.model.BoardScanClassifier
                                    .accumulateFrame(
                                        boardState, emptyList(), positioned,
                                        (fullW * scale).toInt().coerceAtLeast(1),
                                        (fullH * scale).toInt().coerceAtLeast(1),
                                        android.os.SystemClock.elapsedRealtime(),
                                    )
                                updateBoardHint()
                            } else {
                                boxState = com.anglesgirl.labelscanner.model.BoxScanClassifier.accumulate(
                                    boxState, emptyList(), lines
                                )
                                updateBoxHint()
                                if (boxState.isComplete) {
                                    beep()
                                    finishBoxScan()
                                }
                            }
                        }
                    }
                    .addOnFailureListener { boxOcrBusy.set(false) }
                    .addOnCompleteListener { if (!ocrBmp.isRecycled) ocrBmp.recycle() }
            }
            .onFailure {
                boxOcrBusy.set(false)
                if (!ocrBmp.isRecycled) ocrBmp.recycle()
            }
    }

    /** 整箱直播 ML Kit 并行解码：复制帧异步跑，新码并入累计（与 zxing 并集）。 */
    private fun maybeRunBoxMlkit(bmp: Bitmap, rotationDegrees: Int, generation: Int) {
        if (!boxMlkitBusy.compareAndSet(false, true)) return
        val copy = runCatching {
            val full = bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
            // 整箱 ML Kit 只取码值不要位置：4K 原帧复制+处理白费 CPU，与
            // zxing/OCR 抢核。最长边限 2560（整板要位置坐标，保持原帧）。
            val longest = maxOf(full.width, full.height)
            if (!boardScanMode && longest > 2560) {
                val ratio = 2560f / longest
                Bitmap.createScaledBitmap(
                    full,
                    (full.width * ratio).toInt().coerceAtLeast(1),
                    (full.height * ratio).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== full) full.recycle() }
            } else full
        }.getOrNull()
        if (copy == null) {
            boxMlkitBusy.set(false)
            return
        }
        runCatching {
            boxMlkitScanner.process(InputImage.fromBitmap(copy, rotationDegrees))
        }.onSuccess { task ->
            task.addOnSuccessListener { barcodes ->
                if (generation != cameraGeneration || !activityResumed || paused.get()) {
                    return@addOnSuccessListener
                }
                if (boardScanMode) {
                    // 整板：每帧全部码带位置并入关联投票（重复帧是票源，不做新码过滤）。
                    // ML Kit 框坐标在旋转后画面系，帧尺寸按旋转取有效宽高。
                    val positioned = barcodes.mapNotNull { bc ->
                        val v = bc.rawValue?.trim()?.takeIf { it.isNotEmpty() }
                            ?: return@mapNotNull null
                        val box = bc.boundingBox
                        com.anglesgirl.labelscanner.model.PositionedValue(
                            v,
                            box?.centerX()?.toFloat() ?: copy.width / 2f,
                            box?.centerY()?.toFloat() ?: copy.height / 2f,
                        )
                    }
                    if (positioned.isNotEmpty()) {
                        val swap = rotationDegrees == 90 || rotationDegrees == 270
                        val fw = if (swap) copy.height else copy.width
                        val fh = if (swap) copy.width else copy.height
                        runOnUiThread {
                            noteBoardNewSns(positioned, fw, fh, withFocus = false)
                            boardState = com.anglesgirl.labelscanner.model.BoardScanClassifier
                                .accumulateFrame(
                                    boardState, positioned, emptyList(), fw, fh,
                                    android.os.SystemClock.elapsedRealtime(),
                                )
                            updateBoardHint()
                        }
                    }
                    return@addOnSuccessListener
                }
                val fresh = barcodes.mapNotNull { it.rawValue?.trim()?.takeIf { v -> v.isNotEmpty() } }
                    .distinct()
                    .filter { synchronized(boxReportedCodes) { boxReportedCodes.add(it) } }
                if (fresh.isNotEmpty()) {
                    if (Diag.enabled) {
                        Diag.event("scan_mlkit_box", mapOf("found" to fresh.size, "all" to fresh.joinToString(" | ").take(260)))
                    }
                    onCodesCollected(fresh.map { TypedCode(it, false, 0) })
                }
            }.addOnCompleteListener {
                boxMlkitBusy.set(false)
                if (!copy.isRecycled) copy.recycle()
            }
        }.onFailure {
            boxMlkitBusy.set(false)
            if (!copy.isRecycled) copy.recycle()
        }
    }

    /** 连续扫模式：把已记录的集成码一次性带回（点右上「完成」触发）。 */
    private fun finishContinuous() {
        if (seenCodes.isEmpty()) {
            finish()   // 一箱都没扫到：等同取消
            return
        }
        beep()
        setResult(
            RESULT_OK,
            Intent().putStringArrayListExtra(EXTRA_RESULT_CODES, ArrayList(seenCodes)),
        )
        finish()
    }

    /** 连续扫模式：顶部提示与「完成」按钮实时显示已扫箱数。 */
    private fun updateContinuousHint() {
        val n = seenCodes.size
        findViewById<TextView>(R.id.tvScanHint).text =
            "已扫 $n 箱，继续扫下一箱；点右上「完成」结束"
        findViewById<Button>(R.id.btnCloseScan).text = "✓ 完成($n)"
    }

    /** 扫到条码提示音 + 振动 */
    private fun beep() {
        try {
            val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        } catch (_: Exception) {
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        startCamera()
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    override fun onStop() {
        // USBMonitor callbacks (including permission results) must survive onPause;
        // destroy the session only once the Activity is actually stopped.
        stopCameraSource()
        super.onStop()
    }

    override fun onDestroy() {
        torchControl?.onDestroy()
        torchControl = null
        stopCameraSource()
        super.onDestroy()
    }
}
