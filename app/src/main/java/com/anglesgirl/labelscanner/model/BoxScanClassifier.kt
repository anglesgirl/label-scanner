package com.anglesgirl.labelscanner.model

/**
 * 整箱直播扫描的累计状态与分类逻辑（单箱入库「扫整箱」用，纯逻辑、无 Android 依赖）。
 *
 * 用户定下的规则（2026-11-02 CTL-2300HK 标签，9 个 SN 只出 2 个之后重想）：
 * - QTY 就是数量：标签写 9，就是 9 个 SN，够数才算完。
 * - SAP 是物料编码，简单识别（纯数字码）。
 * - 箱号和序列号都是条码，但明显不一样：长得差不多的一批是序列号，
 *   不一样的那一个是箱号。
 * - 序列号没够数就不自动关闭，继续移动相机把全部序列号识别完。
 *
 * 分类顺序（与 BoxParser 一致）：EAN69 → 物料 → SN 批 → 箱号。
 * 先定下的值不再改（后到的帧可能 OCR 糊，不能把已定的物料/QTY/箱号翻掉）。
 */
data class BoxScanState(
    val materialCode: String = "",
    /**
     * 第二物料编码（“二中心编码”）：只有标签上同时出现两个物料编码时才有值
     * （2026-11-17 奔图外箱标签：贴纸码进 D 列，印的 SAP 进这里；与 BoxParser 同规则）。
     * 一旦分出就粘住，后到的帧不能把它翻掉。
     */
    val secondMaterialCode: String = "",
    /**
     * OCR “SAP.” 行后面读到的印制 SAP（跨帧累计，双码判定的另一半）。
     * 不直接示人，只用于判定：条码 SAP 与它不同值时才算双码。
     */
    val sapLabeledMaterial: String = "",
    val qty: Int = 0,
    val boxCode: String = "",
    val productionDate: String = "",
    /** 条码扫到的 69 码（首个 EAN13）；以前扫到就丢弃，整箱记录挂不上 69。 */
    val ean69: String = "",
    /** OCR MODEL/型号行抽到的型号（保守抽取，抽不到留空靠对照表补）。 */
    val model: String = "",
    val serialNumbers: List<String> = emptyList(),
    val allCodes: List<String> = emptyList(),
    /** 箱号是否由单台机器规则（箱号 = 序列号）推得，见 accumulate。 */
    val boxFromSn: Boolean = false,
) {
    val targetKnown: Boolean get() = qty > 0
    val isComplete: Boolean get() = targetKnown && serialNumbers.size >= qty
}

object BoxScanClassifier {

    private val EAN13 = Regex("^69\\d{11}$")
    private val SAP_NUM = Regex("^\\d{10,12}$")
    private val SAP_LABELED = Regex("(?i)SAP[^0-9]{0,3}(\\d{10,12})")
    /** PO# 订单号行（2026-12-21 TL-410X：PO 249522061601 与 SAP 同为 12 位末尾 01，
     *  先到先得把 PO 抢进物料框、真 SAP 201051004101 被放弃）。含 PO# 的行整行跳过，
     *  字段名与值分行时下一行裸数字同样跳过。P0 是 OCR 把 O 读成 0 的常见误读。 */
    private val PO_LINE = Regex("(?i)(?:\\b[PS][O0]\\s*#|采购订单|订单号)")
    /** 箱号：16 位纯数字（如 1110054025000029，条码常带 -9 后缀，先剥掉再认）。 */
    private val BOX16 = Regex("^(\\d{16})(?:-\\d+)?$")
    /** 型号行：MODEL CPJ3000 / 型号：TL-410X（保守：只认带字段名的行）。 */
    private val MODEL_LINE = Regex("(?i)(?:MODEL|型号)\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9\\-]{2,})")

    /**
     * 11/12 位末尾 01（本厂标准料号）优先于 10 位；10 位订单号常被误认成物料。
     * 只有当前值还是 10 位（弱，可能是订单号）时，才让标准料号覆盖它。
     */
    private fun preferMaterial(current: String, candidate: String): String {
        if (current.isEmpty()) return candidate
        val candIsStd = candidate.length in 11..12 && candidate.all { it.isDigit() } && candidate.endsWith("01")
        return if (current.length == 10 && candIsStd) candidate else current
    }

    /** 10 位与 12 位末尾 01 是否同一物料的两种写法（10 位补 01）——是则不算“两个编码”。 */
    private fun isPadPair(a: String, b: String): Boolean =
        (a.length == 10 && b == a + "01") || (b.length == 10 && a == b + "01")

    /**
     * 供拍照路径复用：从 OCR 全文（\n 分行）里取 QTY；读不到返回 0。
     * 与直播路径同一套判定（见 parseQty），两边 QTY 口径一致。
     */
    fun extractQty(ocrText: String): Int =
        parseQty(ocrText.lines().map { it.trim() }.filter { it.isNotEmpty() })
    /**
     * QTY 四档判定（2026-11-02 TL-413 标签教训；2026-11-13 PCS 后缀教训）：
     * 表格是两列，ML Kit 经常把标签列和值列拆成两组行——"QTY." 和 "10 PCS"
     * 未必相邻，只看下一行必然漏读（实测：列优先顺序下旧逻辑 QTY=0，
     * 导致 10 个 SN 已齐却显示"未读到 QTY"、不自动回）。
     * ① 同行 "QTY. 10 PCS"；② 全文有 QTY 标签 + 有 "N PCS" 值行（不要求相邻，
     * 大小写不敏感）；③ 裸 "QTY." 行后 6 行内找裸数字/PCS 值；
     * ④ 兜底：直接拿 PCS 定位——PCS 前面的数字就是数量，不要求先找到 QTY 标签
     * （用户 2026-11-13：QTY 标签本身经常认不出来，绕开它直接找 PCS 更稳）。
     * ① 的后瞻 (?![0-9A-Za-z]) 防 OCR 把 0 读成 O："QTY. 1O PCS" 不能
     * 误判成 1（错目标比没目标更糟：1 个就自动回了）。
     * 2026-11-13：数量后面跟 PCS 时①会漏——"QTY 10PCS" 里数字后紧跟 P，
     * 后瞻把 P 当字母拦掉。改法：数字后先消费可选单位（PCS/PC5/PC/EA，
     * PC5 是 PCS 被 OCR 读成 5 的常见误读），再做后瞻；"1O" 仍被拦住，
     * 因为 O 不是单位开头。
     * 2026-11-13（成品标签 QTY:144 下面跟 0200）：`\s*` 不能放在单位组外面——
     * "QTY:144 0200" 被 OCR 并成一行时，`\s*` 吃掉空格、后瞻看到 0200 的 0
     * 就把 144 否了。改法：`\s*` 收进可选单位组里，后瞻永远只看数字（无单位时）
     * 或单位（有单位时）后面紧跟的那个字符；数字后面是空格就放行（下一个是
     * 独立 token），是字母数字才拦。
     */
    private val QTY_INLINE = Regex("(?i)QTY[^0-9]{0,3}(\\d{1,3})(?:\\s*(?:PCS|PC5|PC|EA))?(?![0-9A-Za-z])")
    private val QTY_BARE = Regex("(?i)^QTY\\.?$")
    private val QTY_PCS_ANY = Regex("^(\\d{1,3})\\s*(?:PCS|PC5|PC|EA)\\.?\\s*$", RegexOption.IGNORE_CASE)
    private val QTY_VALUE = Regex("^(\\d{1,3})\\s*(PCS|PC5|PC|EA)?\\.?$")
    /** ④ 兜底：行内任意位置的 "N PCS"，数字前面不能是字母数字（防 "ABC10PCS" 这种码内数字）。 */
    private val QTY_PCS_BEFORE = Regex("(?<![0-9A-Za-z])(\\d{1,3})\\s*(?:PCS|PC5|PC|EA)(?![0-9A-Za-z])")
    private val DATE_SEP = Regex("(?<!\\d)(\\d{4})[-/. ](\\d{1,2})[-/. ](\\d{1,2})(?!\\d)")
    /** 年月（只有年月时补 01，如生产日期 2026-11 → 2026-11-01）。 */
    private val DATE_YM = Regex("(?<!\\d)(\\d{4})[-/. ](\\d{1,2})(?!\\d)(?!\\s*[-/. ]\\s*\\d)")
    private val DATE8 = Regex("^\\d{8}$")

    private fun parseQty(lines: List<String>): Int {
        for (line in lines) {
            val v = QTY_INLINE.find(line)?.groupValues?.get(1)?.toIntOrNull()
            if (v != null && v in 1..999) return v
        }
        // 中文数量行：「数量 9」「数量:9 PCS」「数量 9 件」。
        for (line in lines) {
            val v = Regex("数量\\s*[:：]?\\s*(\\d{1,3})(?:\\s*(?:PCS|PC5|PC|EA|件|个))?(?![0-9A-Za-z])", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.get(1)?.toIntOrNull()
            if (v != null && v in 1..999) return v
        }
        val hasLabel = lines.any { it.contains("QTY", ignoreCase = true) }
        if (hasLabel) {
            for (line in lines) {
                val v = QTY_PCS_ANY.find(line)?.groupValues?.get(1)?.toIntOrNull()
                if (v != null && v in 1..999) return v
            }
            for (i in lines.indices) {
                if (!QTY_BARE.matches(lines[i])) continue
                for (next in lines.subList(i + 1, minOf(i + 7, lines.size))) {
                    val v = QTY_VALUE.find(next)?.groupValues?.get(1)?.toIntOrNull()
                    if (v != null && v in 1..999) return v
                }
            }
        }
        // ④ 兜底：QTY 标签找不到时，直接拿 PCS 定位——PCS 前面的数字就是数量。
        for (line in lines) {
            val v = QTY_PCS_BEFORE.find(line)?.groupValues?.get(1)?.toIntOrNull()
            if (v != null && v in 1..999) return v
        }
        return 0
    }

    /**
     * 累计一步：新条码 + 新 OCR 行并入状态，返回新状态。
     * 条码与 OCR 行分开传：OCR 行只用来定物料/QTY/日期，不进条码集合。
     */
    fun accumulate(
        state: BoxScanState,
        newBarcodes: Collection<String>,
        ocrLines: List<String>,
    ): BoxScanState {
        var material = state.materialCode
        var qty = state.qty
        var date = state.productionDate
        // 跨帧累计的印制 SAP（OCR “SAP.” 行后面，双码判定的另一半）。
        var sapLabeled = state.sapLabeledMaterial
        var model = state.model

        // OCR 行：定物料 / QTY / 日期（先到先得）。
        // 物料只认两种：整行纯数字，或 "SAP" 后跟的数字 —— SN 条码下方的人读数
        // （如 201220700301V005GN）里截一段 12 位数字不能算物料，UPC 13 位
        // 的前 12 位也不能算，所以不用 find 直接取数字串。
        // QTY 整批判定一次（标签列与值列可能不相邻，见 parseQty），不在逐行里只看下一行。
        if (qty <= 0) {
            qty = parseQty(ocrLines.map { it.trim() }.filter { it.isNotEmpty() })
        }
        var pendingPoLine = false
        var pendingModelLine = false
        var pendingSapLine = false
        for (i in ocrLines.indices) {
            val line = ocrLines[i].trim()
            if (line.isEmpty()) continue
            // PO#/订单号不是物料：整行跳过；字段名与值分行（"PO#" 一行、值下一行）时
            // 下一行裸数字也跳过，否则 PO 值以裸行身份照样抢进物料框。
            if (PO_LINE.containsMatchIn(line)) {
                pendingPoLine = !line.any { it.isDigit() }
                continue
            }
            if (pendingPoLine) {
                pendingPoLine = false
                if (SAP_NUM.matches(line)) continue
            }
            if (model.isEmpty()) {
                MODEL_LINE.find(line)?.groupValues?.get(1)?.let { model = it }
                // 字段名与值分行（"MODEL" 一行、"CPJ3000" 下一行）：下一行像型号就取。
                if (model.isEmpty() && pendingModelLine &&
                    Regex("^[A-Za-z0-9][A-Za-z0-9\\-]{2,}$").matches(line) &&
                    line.any { it.isLetter() }) model = line
                pendingModelLine = line.equals("MODEL", true) || line == "型号"
            }
            // 字段名与值分行（"SAP." 一行、值下一行，两列表格 OCR 常见拆法，
            // 与 QTY/MODEL 同坑）：下一行裸数字就是印制 SAP，必须记进
            // sapLabeled，否则双码判定不成立、印制 SAP 以裸行身份先占物料框，
            // 贴纸条码后到也翻不过来（2026-12-23 CPJ3000 单测坐实；真机那次
            // 物料对是 OCR 同行/条码先到的运气）。双码规则本身不变。
            if (SAP_NUM.matches(line)) {
                material = preferMaterial(material, line)
                if (pendingSapLine) sapLabeled = preferMaterial(sapLabeled, line)
            } else SAP_LABELED.find(line)?.groupValues?.get(1)?.let {
                material = preferMaterial(material, it)
                sapLabeled = preferMaterial(sapLabeled, it)
            }
            pendingSapLine = Regex("(?i)^SAP\\.?$").matches(line)
            if (date.isEmpty()) {
                // 逐个候选试：先出现的假日期（年份不合理等）不能挡住真日期；
                // 只有年月（2026-12）补 01 当 1 号。
                date = DATE_SEP.findAll(line).firstNotNullOfOrNull { g ->
                    normalizeDate(
                        g.groupValues[1].toIntOrNull(),
                        g.groupValues[2].toIntOrNull(),
                        g.groupValues[3].toIntOrNull(),
                    )
                } ?: DATE_YM.findAll(line).firstNotNullOfOrNull { g ->
                    normalizeDate(
                        g.groupValues[1].toIntOrNull(),
                        g.groupValues[2].toIntOrNull(),
                        1,
                    )
                } ?: if (DATE8.matches(line)) {
                    normalizeDate(
                        line.substring(0, 4).toIntOrNull(),
                        line.substring(4, 6).toIntOrNull(),
                        line.substring(6, 8).toIntOrNull(),
                    ) ?: ""
                } else ""
            }
        }

        // 条码集合：去重、保首次出现顺序。
        val codes = (state.allCodes + newBarcodes.map { it.trim() }.filter { it.isNotEmpty() }).distinct()
        // 16 位纯数字码是箱号（1110054025000029），先认出来，不进物料也不进 SN 聚类。
        // 它与序列号共用前 10 位前缀，若不先摘出来，clusterSn 会把它算进 SN 批。
        val box16 = codes.firstNotNullOfOrNull { BOX16.find(it)?.groupValues?.get(1) }
        // 条码里的纯数字码也是物料（BoxParser 规则 2）。
        // 11/12 位末尾 01 的标准料号优先于 10 位（订单号）。
        // 先算出条码候选（双码判定要用），再按老规则补位：只有 OCR 还没定下物料
        // 时，条码才填进来 —— 单个编码的标签行为不变。
        val sapCandidates = codes.filter { SAP_NUM.matches(it) }
        val barcodeMaterial = sapCandidates.firstOrNull { it.length in 11..12 && it.endsWith("01") }
            ?: sapCandidates.firstOrNull()
            ?: ""
        // 混合码：排除 EAN69 与物料码，剩下的才参与 SN/箱号之分。
        // 16 位箱号码已摘出，不参与。
        val mixed = codes.filter { !EAN13.matches(it) && !SAP_NUM.matches(it) && BOX16.find(it) == null }
        // SN 前缀佐证（2026-12-21 TL-410X）：一箱 SN 以 SAP 物料号开头
        // （201051004101AA06xx），≥2 个 SN 共享同一 12 位纯数字前缀时，
        // 该前缀就是 SAP，优先级最高——压过先到的 PO 条码/裸行值。
        // PO 与 SAP 同为 12 位末尾 01 时 preferMaterial 分不清，只有 SN 前缀能分。
        // 两道守卫缺一不可（2026-12-22 真机：SN 111032840300334 纯数字 15 位，
        // 前 12 位 111032840300 尾 00 被当物料填进框）：① SN 必须含字母
        // （与 BoxParser/LabelParser 同规则，纯数字长码的前缀只是流水段）；
        // ② 前缀必须末尾 01（标准料号 10 位补 01，尾数不对就不是物料）。
        val snPrefix = mixed.filter {
            it.length > 12 && it.take(12).all { ch -> ch.isDigit() } &&
                it.take(12).endsWith("01") && it.any { ch -> ch.isLetter() }
        }
            .groupBy { it.take(12) }.entries.maxByOrNull { it.value.size }
            ?.takeIf { it.value.size >= 2 }?.key
        if (snPrefix != null) {
            material = snPrefix
        } else if (material.isEmpty()) {
            material = barcodeMaterial
        }
        var sns = when {
            material.isNotEmpty() -> {
                val prefixed = mixed.filter { it.startsWith(material) }
                if (prefixed.isNotEmpty()) prefixed else clusterSn(mixed)
            }
            else -> clusterSn(mixed)
        }
        // 箱号（2026-11-13 用户实测纠正：箱号扫不到时绝不拿 SN 顶替）。
        // 旧逻辑是“第一个不在 SN 批里的混合码就是箱号”，但 SN 批没确立时
        // sns 为空，第一个混合码（往往是 SN）就被当成箱号填进去，之后还
        // 锁死不再改。改成三档，只在有把握时才定箱号：
        //  ① SN 批已确立（≥2 个）：批外的第一个混合码就是箱号；
        //  ② 单台机器：唯一的 SN 就是箱号（业务规则“箱号=SN”，与 BoxParser 一致）；
        //  ③ 只有一个混合码、SN 批没确立、QTY=1：不像箱号的码就是 SN（单台），
        //     像箱号（CA/PA 长码）的码就是箱号本身，SN 还没扫到；
        //  其余情况（SN 批没确立）：箱号留空，等扫到再说，绝不猜。
        // CA/PA 开头 ≥14 位长码就是箱号（TL-410X 的 CA70127P01303342 等，
        // 与 LabelParser/BoxParser 同规则）：直接归箱号、不进 SN，也不等
        // SN 批确立。先从 SN 集里摘掉，防聚类误收。
        fun looksBoxCode(v: String) = v.length >= 14 &&
            (v.startsWith("CA", ignoreCase = true) || v.startsWith("PA", ignoreCase = true))
        sns = sns.filterNot { looksBoxCode(it) }
        var box = state.boxCode
        var boxFromSn = state.boxFromSn
        if (box.isEmpty()) {
            // 16 位纯数字码就是箱号（已从 SN 聚类中摘出），直接定，不走三档猜。
            if (box16 != null) {
                box = box16
            } else {
                box = mixed.firstOrNull { looksBoxCode(it) } ?: ""
            }
        } else if (!looksBoxCode(box) && box16 == null) {
            // 早先帧 SN 批外猜的箱号，后来真 CA/PA 箱号扫出来了就换掉，不锁死错值。
            mixed.firstOrNull { looksBoxCode(it) }?.let {
                box = it
                boxFromSn = false
            }
        }
        if (box.isEmpty()) {
            val hasIntegrated = codes.any { it.contains(',') || it.contains(';') }
            when {
                sns.size >= 2 -> {
                    box = mixed.firstOrNull { it !in sns } ?: ""
                }
                sns.size == 1 && qty == 1 && !hasIntegrated -> {
                    box = sns.first()
                    boxFromSn = true
                }
                sns.isEmpty() && mixed.size == 1 && qty == 1 -> {
                    val only = mixed.first()
                    val looksBox = only.length >= 14 &&
                        (only.startsWith("CA", ignoreCase = true) || only.startsWith("PA", ignoreCase = true))
                    if (looksBox) {
                        box = only
                    } else {
                        sns = listOf(only)
                        box = only
                        boxFromSn = true
                    }
                }
            }
        }

        // ---- 双物料编码（2026-11-17 奔图外箱标签，与 BoxParser 同规则）----
        // 只有条码来的 SAP（贴纸码）与 OCR “SAP.” 行后面的印制 SAP 同时出现且
        // 不同值时才区分；单个编码走老路。条码优先于 OCR：早先帧 OCR 先把印制 SAP
        // 定进物料框，后来帧贴纸条码扫出来时，D 列改成贴纸码、印制 SAP 进第二编码。
        // 一旦分出双码，第二编码就粘住（后到的帧 OCR 糊也不能把它翻掉）。
        var secondMaterial = state.secondMaterialCode
        if (snPrefix != null && barcodeMaterial != snPrefix) {
            // SN 前缀已定 SAP，条码候选不是它 → 那是 PO 号，不是贴纸码，
            // 不成立双码；早先帧误分的第二编码一并清掉。
            secondMaterial = ""
        } else if (barcodeMaterial.isNotEmpty() && sapLabeled.isNotEmpty() &&
            barcodeMaterial != sapLabeled && !isPadPair(barcodeMaterial, sapLabeled)
        ) {
            material = barcodeMaterial
            secondMaterial = sapLabeled
        }

        return BoxScanState(
            ean69 = state.ean69.ifEmpty { codes.firstOrNull { EAN13.matches(it) } ?: "" },
            model = model,
            materialCode = material,
            secondMaterialCode = secondMaterial,
            sapLabeledMaterial = sapLabeled,
            qty = qty,
            boxCode = box,
            productionDate = date,
            serialNumbers = sns,
            allCodes = codes,
            boxFromSn = boxFromSn,
        )
    }

    /**
     * 无物料时的 SN 批判定：按前 10 位分组，最大的一批（≥2 个）就是序列号批。
     * 原理：同一箱的 SN 共享物料前缀（12 位 SAP 时前 10 位必然相同），
     * 而箱号（CA/TP/PA…）与 UPC 的前 10 位各不相同，落不到同一组。
     * 没有任何一组 ≥2 个时无法区分，返回空（箱号留空，等物料读到后再分）。
     *
     * 前 10 位没成批时再按前 8 位试一次 —— 奔图外箱标签的 SN 是 VA1RV000xx
     * （10 位，只共享前 8 位“VA1RV000”），前 10 位分组永远成不了批，
     * 不加这一档扫整箱在这种标签上一个 SN 都收不到（2026-11-17 实测）。
     */
    private fun clusterSn(mixed: List<String>): List<String> {
        if (mixed.isEmpty()) return emptyList()
        for (prefixLen in listOf(10, 8)) {
            val groups = mixed.groupBy { it.take(prefixLen) }.values
            val batch = groups.maxByOrNull { it.size } ?: return emptyList()
            if (batch.size >= 2) return batch
        }
        return emptyList()
    }

    private fun normalizeDate(yIn: Int?, m: Int?, d: Int?): String? {
        if (yIn == null || m == null || d == null) return null
        // 年份只认 202x（2026-12-22 真机年月标签 2026-12 识别成 28260101）：
        // 282x 是 OCR 把 0 读成 8，纠回 202x；其余年份不认，留空等下一帧。
        // 真实日历校验：2 月 30 日等不可能日期不认。
        val y = if (yIn in 2820..2829) yIn - 800 else yIn
        if (y !in 2020..2029) return null
        return try {
            java.time.LocalDate.of(y, m, d)
            "%04d%02d%02d".format(y, m, d)
        } catch (_: java.time.DateTimeException) {
            null
        }
    }
}
