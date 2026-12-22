package com.anglesgirl.labelscanner.model

import kotlin.math.hypot

/**
 * 整板直播采集的累计状态与按台关联逻辑（单条入库「扫整板」用，纯逻辑、无 Android 依赖）。
 *
 * 与整箱的根本区别（2026-12-22 用户）：一箱内物料/日期都一样、只判定一次；
 * 一板上每台物料/日期不一定一样，**绝不能全局粘住套所有台**。所以这里
 * 以 SN 为台的身份，每台的物料/日期/69/型号各自独立累计、独立判定。
 *
 * 关联判定（同帧位置就近 + 多帧投票）：
 * 1. SN 条码解出一次就收台（Code128 自带校验位，与整箱同理，免共识）；
 *    SN 自带物料前缀（前 12 位纯数字末尾 01 + 含字母）时物料是自证的，
 *    直接定，不需要关联投票。
 * 2. 物料/日期/69/型号候选（条码或 OCR 行，带画面中心点）只在**同一帧**里
 *    与同帧 SN 做位置关联：投给距离最近的 SN，但必须同时满足
 *    ① 距离 ≤ 画面对角线 45%（太远多半是邻台/邻板标签）；
 *    ② 第二近的 SN 距离 ≥ 最近的 1.4 倍 + 对角线 2%（等距 = 分不清归哪台，
 *       宁可不投，也不猜）。同帧只有一个 SN 时免间隔条件（画面里就一台）。
 * 3. 每台每字段按值计票（同帧同值只计一票）：≥2 票且严格最高才算定下；
 *    票数不够或最高票打平 → 字段留空、标待确认，绝不拿别台的值顶。
 *    后来 rival 票数反超则改判新值（仍须严格最高），打平自动退回待确认。
 * 4. OCR 帧自带关联：OCR 行里若读到某台 SN 的人读文本，该行位置当这台的
 *    锚点，同帧日期/型号/物料行按同一套就近规则投给它。
 * 5. 完成判定：整板台数未知、没有 QTY 可数，不自动回；手动点完成，
 *    界面显示「已稳定 N 秒」（无新台/无新定字段的时长）供判断扫完没有。
 */
data class BoardUnit(
    val sn: String,
    val materialCode: String = "",
    val productionDate: String = "",
    val ean69: String = "",
    val model: String = "",
    /** 待确认字段名（material/date）：有候选但票数不够或打平。 */
    val pendingFields: Set<String> = emptySet(),
) {
    val isComplete: Boolean get() = materialCode.isNotBlank() && productionDate.isNotBlank()
}

/** 带画面中心点的观测值，坐标为原图像素。 */
data class PositionedValue(val value: String, val cx: Float, val cy: Float)

data class BoardScanState(
    val units: List<BoardUnit> = emptyList(),
    /** 每台每字段的票箱：sn -> field -> value -> 票数。 */
    val votes: Map<String, Map<String, Map<String, Int>>> = emptyMap(),
    /** SN 自证物料（前缀/SAP 段码），不走投票、直接定。 */
    val intrinsicMaterial: Map<String, String> = emptyMap(),
    val intrinsicDate: Map<String, String> = emptyMap(),
    val intrinsicEan: Map<String, String> = emptyMap(),
    /** 最近一次有进展（新台或新字段定下）的时刻，稳定期判定用。 */
    val lastProgressAt: Long = 0L,
) {
    val completeCount: Int get() = units.count { it.isComplete }
    val pendingCount: Int get() = units.count { !it.isComplete }
}

object BoardScanClassifier {

    private val PO_LINE = Regex("(?i)(?:\\b[PS][O0]\\s*#|采购订单|订单号)")
    private val SAP_LABELED = Regex("(?i)SAP[^0-9]{0,3}(\\d{10,12})")
    private val MODEL_LINE = Regex("(?i)(?:MODEL|型号)\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9\\-]{2,})")
    private val TRAY = Regex("^TP\\d{8}$", RegexOption.IGNORE_CASE)

    /** 定字段所需最少票数（关联投票；OCR 小共识也含在内）。 */
    const val CONFIRM_VOTES = 2
    private const val MAX_DIST_RATIO = 0.45
    private const val MARGIN_RATIO = 1.4
    private const val MARGIN_ABS_RATIO = 0.02

    /**
     * 累计一帧观测。barcodes 与 ocrLines 应来自同一引擎的同一帧
     * （位置坐标同系）；不同引擎分开调用，各自成帧投票。
     */
    fun accumulateFrame(
        state: BoardScanState,
        barcodes: List<PositionedValue>,
        ocrLines: List<PositionedValue>,
        frameW: Int,
        frameH: Int,
        nowMs: Long,
    ): BoardScanState {
        if (frameW <= 0 || frameH <= 0) return state
        val diag = hypot(frameW.toDouble(), frameH.toDouble())
        val votes = state.votes.mapValues { (_, f) ->
            f.mapValues { (_, v) -> v.toMutableMap() }.toMutableMap()
        }.toMutableMap()
        val intrinsicMat = state.intrinsicMaterial.toMutableMap()
        val intrinsicDate = state.intrinsicDate.toMutableMap()
        val intrinsicEan = state.intrinsicEan.toMutableMap()
        val knownSns = state.units.map { it.sn }.toMutableSet()
        var progressed = false

        // ---- 本帧 SN 锚点：条码 SN + OCR 行里读到的已知/新 SN 人读文本 ----
        data class Anchor(val sn: String, val cx: Float, val cy: Float)
        val anchors = mutableListOf<Anchor>()
        // 字段候选：(field, value, cx, cy)
        val candidates = mutableListOf<Triple<String, String, PositionedValue>>()

        fun registerSn(sn: String, cx: Float, cy: Float) {
            if (anchors.none { it.sn == sn }) anchors += Anchor(sn, cx, cy)
            if (knownSns.add(sn)) progressed = true
            // SN 前缀自证物料（与整箱同守卫：含字母 + 前 12 位末尾 01）。
            if (sn.length > 12 && sn.take(12).all { it.isDigit() } &&
                sn.take(12).endsWith("01") && sn.any { it.isLetter() } &&
                intrinsicMat[sn] == null
            ) {
                intrinsicMat[sn] = sn.take(12)
                progressed = true
            }
        }

        for (b in barcodes) {
            val v = b.value.trim()
            if (v.isEmpty() || TRAY.matches(v)) continue
            if (v.contains("||")) {
                // SAP 9 段码自带全部字段，直接成台，不走关联。
                val r = LabelParser.parseSapCode(v)
                if (r.serialNumber.isNotBlank()) {
                    registerSn(r.serialNumber, b.cx, b.cy)
                    if (r.materialCode.isNotBlank()) intrinsicMat[r.serialNumber] =
                        LabelParser.normalizeMaterial(r.materialCode)
                    if (r.productionDate.isNotBlank()) intrinsicDate[r.serialNumber] = r.productionDate
                    if (r.ean69.isNotBlank()) intrinsicEan[r.serialNumber] = r.ean69
                    progressed = true
                }
                continue
            }
            when (val cls = LabelParser.classify(v)) {
                null -> Unit // 分不清的码不收台、不当候选（采集层已全量拿到，分析层不猜）
                else -> when (cls.first) {
                    "sn" -> registerSn(cls.second, b.cx, b.cy)
                    "material10", "material11", "material12" ->
                        candidates += Triple("material", LabelParser.normalizeMaterial(cls.second), b)
                    "ean" -> candidates += Triple("ean69", cls.second, b)
                    "date" -> candidates += Triple("date", cls.second, b)
                    // box（箱号/CA/PA 长码）不是单台字段，不参与关联
                }
            }
        }

        // OCR 行：先找 SN 锚点（行内含已知 SN 或整行像 SN），其余行抽字段候选。
        var pendingPo = false
        for (line in ocrLines) {
            val t = line.value.trim()
            if (t.isEmpty()) continue
            if (PO_LINE.containsMatchIn(t)) {
                pendingPo = !t.any { it.isDigit() }
                continue
            }
            if (pendingPo) {
                pendingPo = false
                if (t.matches(Regex("^\\d{10,12}$"))) continue
            }
            // SN 人读行：整行就是 SN，或 S/N: 后跟 SN。
            val snText = Regex("(?i)(?:S/N|SN|序列号)\\s*[:：]?\\s*([A-Za-z0-9]{6,30})")
                .find(t)?.groupValues?.get(1)
                ?: t.takeIf { LabelParser.classify(it)?.first == "sn" }
            if (snText != null && LabelParser.classify(snText)?.first == "sn") {
                // OCR 读到的 SN 不新收台（OCR 误读会造假台），只给已知台当锚点；
                // 新台只认条码。锚点让同帧日期/型号行能关联到这台。
                if (snText in knownSns) registerSn(snText, line.cx, line.cy)
                continue
            }
            MODEL_LINE.find(t)?.groupValues?.get(1)?.let {
                candidates += Triple("model", it, line)
            }
            SAP_LABELED.find(t)?.groupValues?.get(1)?.let {
                candidates += Triple("material", LabelParser.normalizeMaterial(it), line)
            } ?: run {
                val cls = LabelParser.classify(t)
                when (cls?.first) {
                    "material10", "material11", "material12" ->
                        candidates += Triple("material", LabelParser.normalizeMaterial(cls.second), line)
                    "ean" -> candidates += Triple("ean69", cls.second, line)
                    "date" -> candidates += Triple("date", cls.second, line)
                }
            }
            LabelParser.extractDateInline(t)?.let {
                candidates += Triple("date", it, line)
            }
        }

        // ---- 位置关联投票 ----
        // 同帧同台同字段同值只计一票（防同值多候选在一帧刷票）。
        val castThisFrame = mutableSetOf<Triple<String, String, String>>()
        if (anchors.isNotEmpty()) {
            for ((field, value, pos) in candidates) {
                val ranked = anchors
                    .map { it to hypot((it.cx - pos.cx).toDouble(), (it.cy - pos.cy).toDouble()) }
                    .sortedBy { it.second }
                val (nearest, d1) = ranked.first()
                if (d1 > diag * MAX_DIST_RATIO) continue
                if (ranked.size > 1) {
                    val d2 = ranked[1].second
                    if (d2 < d1 * MARGIN_RATIO + diag * MARGIN_ABS_RATIO) continue
                }
                if (!castThisFrame.add(Triple(nearest.sn, field, value))) continue
                val fieldVotes = votes.getOrPut(nearest.sn) { mutableMapOf() }
                    .getOrPut(field) { mutableMapOf() }
                fieldVotes[value] = (fieldVotes[value] ?: 0) + 1
            }
        }

        // ---- 重建每台字段（定下/待确认） ----
        val prevBySn = state.units.associateBy { it.sn }
        val units = knownSns.map { sn ->
            fun decided(field: String, intrinsic: String?): Pair<String, Boolean> {
                if (!intrinsic.isNullOrBlank()) return intrinsic to false
                val box = votes[sn]?.get(field).orEmpty()
                if (box.isEmpty()) return "" to false
                val sorted = box.entries.sortedByDescending { it.value }
                val top = sorted.first()
                val strictTop = sorted.size == 1 || sorted[1].value < top.value
                return if (top.value >= CONFIRM_VOTES && strictTop) top.key to false
                else "" to true
            }
            val (material, matPending) = decided("material", intrinsicMat[sn])
            val (date, datePending) = decided("date", intrinsicDate[sn])
            val (ean, _) = decided("ean69", intrinsicEan[sn])
            val (model, _) = decided("model", null)
            val pending = mutableSetOf<String>()
            if (matPending) pending += "material"
            if (datePending) pending += "date"
            BoardUnit(sn, material, date, ean, model, pending)
        }.sortedBy { prevBySn[it.sn]?.let { _ -> state.units.indexOfFirst { u -> u.sn == it.sn } } ?: Int.MAX_VALUE }

        // 进展判定：新台，或某台字段从空变定下。
        if (!progressed) {
            progressed = units.any { u ->
                val p = prevBySn[u.sn]
                p != null && ((p.materialCode.isBlank() && u.materialCode.isNotBlank()) ||
                    (p.productionDate.isBlank() && u.productionDate.isNotBlank()))
            }
        }
        return BoardScanState(
            units = units,
            votes = votes,
            intrinsicMaterial = intrinsicMat,
            intrinsicDate = intrinsicDate,
            intrinsicEan = intrinsicEan,
            lastProgressAt = if (progressed) nowMs else state.lastProgressAt,
        )
    }
}
