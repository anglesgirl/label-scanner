package com.anglesgirl.labelscanner.model

/**
 * 对单匹配纯逻辑（vc71）：任意单据先变成对单表（应收清单），再逐台扫
 * 物料号 + 序列号与单匹配计数，全部齐了才能确认签名放行。
 *
 * 规则（不写死任何一张单）：
 * - 每台必须同时有物料号和序列号，缺任一不计数；
 * - 物料在单内且该行未满 → 计入该行（同物料多行时按行序先填未满行）；
 * - SN 重复（不分大小写）→ 拒绝；
 * - 物料不在单内 → 拒绝不计入；
 * - 该物料各行都已满再扫 → 超量警告不计入；
 * - 撤销一台计数回退；全部行已收 = 应收才算完成（可确认）。
 *
 * 物料归一化与单据/台账口径一致：10 位补 01 成 12 位
 * （[SlipOcrParser.normalizeMaterial]），单上写 10 位、标签扫出 12 位也对得上。
 */
class ReconcileMatcher(
    val lines: List<Line>,
    units: List<Unit> = emptyList(),
) {
    /** 对单表一行：物料 / 描述 / 应收数量 / 仓位（描述、仓位可空）。 */
    data class Line(
        val materialCode: String,
        val description: String = "",
        val expected: Int,
        val location: String = "",
    ) {
        val normalizedMaterial: String get() = SlipOcrParser.normalizeMaterial(materialCode)
    }

    /** 已计入的一台：SN + 物料 + 落在哪一行（lineIndex）+ 采集附带字段。 */
    data class Unit(
        val serialNumber: String,
        val materialCode: String,
        val lineIndex: Int,
        val productionDate: String = "",
        val ean69: String = "",
        val model: String = "",
        val scannedAt: Long = 0L,
    )

    enum class Outcome {
        ACCEPTED,        // 计入某行
        MISSING_MATERIAL,// 没识别到物料号，不计数
        MISSING_SN,      // 没识别到序列号，不计数
        DUPLICATE_SN,    // SN 已扫过，拒绝
        NOT_IN_SLIP,     // 物料不在单内，拒绝
        OVER_QUANTITY,   // 该物料已满，超量不计入
    }

    /** 一次扫描的判定结果；lineIndex/remaining 供界面即时反馈（哪行、还差几台）。 */
    data class ScanResult(
        val outcome: Outcome,
        val lineIndex: Int = -1,
        val remainingOnLine: Int = -1,
        val unit: Unit? = null,
    ) {
        val accepted: Boolean get() = outcome == Outcome.ACCEPTED
    }

    enum class LineStatus { NOT_STARTED, IN_PROGRESS, COMPLETE }

    private val _units = units.toMutableList()
    val units: List<Unit> get() = _units.toList()

    fun receivedOnLine(lineIndex: Int): Int = _units.count { it.lineIndex == lineIndex }

    fun remainingOnLine(lineIndex: Int): Int =
        (lines[lineIndex].expected - receivedOnLine(lineIndex)).coerceAtLeast(0)

    fun lineStatus(lineIndex: Int): LineStatus {
        val received = receivedOnLine(lineIndex)
        return when {
            received <= 0 -> LineStatus.NOT_STARTED
            received >= lines[lineIndex].expected -> LineStatus.COMPLETE
            else -> LineStatus.IN_PROGRESS
        }
    }

    val totalExpected: Int get() = lines.sumOf { it.expected.coerceAtLeast(0) }
    val totalReceived: Int get() = _units.size

    /** 还差的行（下标 → 差几台），确认按钮禁用时显示差哪些行。 */
    fun missingLines(): List<Pair<Int, Int>> =
        lines.indices.map { it to remainingOnLine(it) }.filter { it.second > 0 }

    /** 全部行已收 = 应收才可确认；空单/应收为 0 的行不算完成。 */
    val isComplete: Boolean
        get() = lines.isNotEmpty() &&
            lines.all { it.expected > 0 } &&
            missingLines().isEmpty() &&
            totalReceived == totalExpected

    fun hasSerial(serialNumber: String): Boolean {
        val sn = serialNumber.trim()
        return sn.isNotEmpty() && _units.any { it.serialNumber.trim().equals(sn, ignoreCase = true) }
    }

    /**
     * 逐台判定并（通过时）计入。判定顺序：缺字段 → 重复 SN → 单外物料 → 超量 → 计入。
     * 不通过时状态不变。
     */
    fun scan(
        materialCode: String,
        serialNumber: String,
        productionDate: String = "",
        ean69: String = "",
        model: String = "",
        scannedAt: Long = System.currentTimeMillis(),
    ): ScanResult {
        val material = SlipOcrParser.normalizeMaterial(materialCode.trim())
        val sn = serialNumber.trim()
        if (material.isEmpty()) return ScanResult(Outcome.MISSING_MATERIAL)
        if (sn.isEmpty()) return ScanResult(Outcome.MISSING_SN)
        if (hasSerial(sn)) return ScanResult(Outcome.DUPLICATE_SN)

        val candidates = lines.indices.filter { lines[it].normalizedMaterial == material }
        if (candidates.isEmpty()) return ScanResult(Outcome.NOT_IN_SLIP)

        val target = candidates.firstOrNull { remainingOnLine(it) > 0 }
            ?: return ScanResult(Outcome.OVER_QUANTITY, lineIndex = candidates.last(), remainingOnLine = 0)

        val unit = Unit(
            serialNumber = sn,
            materialCode = material,
            lineIndex = target,
            productionDate = productionDate.trim(),
            ean69 = ean69.trim(),
            model = model.trim(),
            scannedAt = scannedAt,
        )
        _units += unit
        return ScanResult(Outcome.ACCEPTED, target, remainingOnLine(target), unit)
    }

    /** 撤销误扫一台：按 SN 移除，计数随之回退。找不到返回 null。 */
    fun undo(serialNumber: String): Unit? {
        val sn = serialNumber.trim()
        val idx = _units.indexOfFirst { it.serialNumber.trim().equals(sn, ignoreCase = true) }
        if (idx < 0) return null
        return _units.removeAt(idx)
    }

    companion object {
        /**
         * 通用文本 → 对单表行：拍单据 OCR 原文、粘贴文本都走这里。
         *
         * 先逐行解析（物料编码为锚：10–12 位数字；数量取 PCS 前最后一个整数，
         * 或 "×3 / 3台 / 3件"，或行尾整数；物料与数量之间的文字作描述；
         * PCS 后两个 4 位数取第二个作仓位——与免费入库单列序一致）。
         * 逐行解析一行都得不到时（OCR 把表格切碎、物料与数量不在同一行），
         * 回落现有 [SlipOcrParser.parseInboundTable] 按物料切段解析。
         * 数量读不到的行 expected=0，预览里手填，不猜。
         */
        fun parseText(text: String): List<Line> {
            val byLine = text.split('\n').mapNotNull { parseTextLine(it) }
            // 逐行与按物料切段两种解析合并补空（vc73）：旧版逐行只要有一行
            // 读到数量就整表用逐行结果，其余行数量空/仓位错位也不补——
            // 照片导入退料单 25 行大半数量空就是这么来的。
            val table = SlipOcrParser.parseInboundTable(text)
            if (table.rows.isEmpty()) return byLine
            if (byLine.isEmpty()) {
                return table.rows.map { row ->
                    Line(
                        materialCode = SlipOcrParser.normalizeMaterial(row.materialCode),
                        expected = row.quantity ?: 0,
                        location = table.location,
                    )
                }
            }
            // 切段结果按物料+出现序对位，只补逐行缺的数量/仓位，不覆盖已有值
            val segByKey = mutableMapOf<Pair<String, Int>, SlipOcrParser.TableRow>()
            val nth = mutableMapOf<String, Int>()
            for (row in table.rows) {
                val mat = SlipOcrParser.normalizeMaterial(row.materialCode)
                val k = nth.getOrDefault(mat, 0)
                nth[mat] = k + 1
                segByKey[mat to k] = row
            }
            val nthLine = mutableMapOf<String, Int>()
            return byLine.map { line ->
                val mat = line.normalizedMaterial
                val k = nthLine.getOrDefault(mat, 0)
                nthLine[mat] = k + 1
                val seg = segByKey[mat to k]
                line.copy(
                    expected = if (line.expected > 0) line.expected else seg?.quantity ?: 0,
                    location = line.location.ifEmpty { table.location },
                )
            }
        }

        /**
         * 多帧共识（动态扫单/同图多变体）：无条码单据单帧 OCR 不可信，
         * 重复一致才算正确。
         * - 行集合：物料在 ≥2 帧出现才收（单帧才有可能是误读的假行）；
         *   只有 1 帧时原样返回（粘贴/PDF 单次解析不走这里）。
         * - 数量：同一数量在 ≥2 帧一致且严格多于其它读数才定；
         *   打平/只读到一次 → 0 留空手填，绝不猜。
         * - 描述/仓位取出现最多的非空值；行序按首次出现。
         * 同物料多行时按帧内出现序对位（第 k 次出现对第 k 行）。
         */
        fun consensus(frames: List<List<Line>>): List<Line> {
            val usable = frames.filter { it.isNotEmpty() }
            if (usable.size <= 1) return usable.firstOrNull().orEmpty()
            // key = 物料 + 帧内第几次出现
            val order = mutableListOf<Pair<String, Int>>()
            val seenInFrames = mutableMapOf<Pair<String, Int>, Int>()
            val qtyVotes = mutableMapOf<Pair<String, Int>, MutableMap<Int, Int>>()
            val descVotes = mutableMapOf<Pair<String, Int>, MutableMap<String, Int>>()
            val locVotes = mutableMapOf<Pair<String, Int>, MutableMap<String, Int>>()
            for (frame in usable) {
                val nth = mutableMapOf<String, Int>()
                for (line in frame) {
                    val mat = line.normalizedMaterial
                    val k = nth.getOrDefault(mat, 0)
                    nth[mat] = k + 1
                    val key = mat to k
                    if (key !in seenInFrames) order += key
                    seenInFrames[key] = (seenInFrames[key] ?: 0) + 1
                    if (line.expected > 0) {
                        val v = qtyVotes.getOrPut(key) { mutableMapOf() }
                        v[line.expected] = (v[line.expected] ?: 0) + 1
                    }
                    if (line.description.isNotBlank()) {
                        val v = descVotes.getOrPut(key) { mutableMapOf() }
                        v[line.description] = (v[line.description] ?: 0) + 1
                    }
                    if (line.location.isNotBlank()) {
                        val v = locVotes.getOrPut(key) { mutableMapOf() }
                        v[line.location] = (v[line.location] ?: 0) + 1
                    }
                }
            }
            return order.filter { (seenInFrames[it] ?: 0) >= 2 }.map { key ->
                val votes = qtyVotes[key].orEmpty()
                val top = votes.maxByOrNull { it.value }
                val qty = if (top != null && top.value >= 2 &&
                    votes.values.count { it == top.value } == 1
                ) top.key else 0
                Line(
                    materialCode = key.first,
                    description = descVotes[key]?.maxByOrNull { it.value }?.key.orEmpty(),
                    expected = qty,
                    location = locVotes[key]?.maxByOrNull { it.value }?.key.orEmpty(),
                )
            }
        }

        /** 多帧 OCR 原文 → 共识对单表。 */
        fun parseFrames(texts: List<String>): List<Line> =
            consensus(texts.map { parseText(it) })

        private val MATERIAL_RE = Regex("(?<![0-9A-Za-z])[0-9]{10,12}(?![0-9A-Za-z])")

        private fun parseTextLine(raw: String): Line? {
            val line = raw.trim()
            if (line.isEmpty()) return null
            val m = MATERIAL_RE.find(line) ?: return null
            val material = SlipOcrParser.normalizeMaterial(m.value)
            val rest = line.substring(m.range.last + 1)

            var qty: Int? = null
            var location = ""
            var descriptionEnd = rest.length

            val pcsIdx = rest.indexOf("PCS", ignoreCase = true)
            if (pcsIdx >= 0) {
                descriptionEnd = pcsIdx
                val afterNums = Regex("\\d+").findAll(rest.substring(pcsIdx + 3))
                    .map { it.value }.toList()
                val firstAfter = afterNums.firstOrNull()
                if (firstAfter != null && firstAfter.length in 1..3) {
                    // 退料单列序：单位 PCS 在前，需求数量紧跟其后，
                    // 再后面手写入库数（忽略）、仓位 4 位数。
                    qty = firstAfter.toIntOrNull()?.takeIf { it >= 1 }
                    location = afterNums.drop(1).firstOrNull { it.length == 4 }.orEmpty()
                } else {
                    // 免费入库单列序：数量紧贴 PCS 前（描述里的 2023/V1 不紧贴，
                    // 不当数量），PCS 后两个 4 位数 = 工厂、仓位。
                    val before = rest.substring(0, pcsIdx)
                    val adj = Regex("(\\d{1,7})\\s*$").find(before)
                    if (adj != null) {
                        qty = adj.groupValues[1].toIntOrNull()?.takeIf { it in 1..999999 }
                        descriptionEnd = adj.range.first
                    }
                    val codes = afterNums.filter { it.length == 4 }
                    location = when {
                        codes.size >= 2 -> codes[1]
                        codes.size == 1 -> codes[0]
                        else -> ""
                    }
                }
            }
            if (qty == null) {
                // "×3" / "x3" / "*3"
                val times = Regex("[×xX*]\\s*(\\d{1,6})(?!\\d)").find(rest)
                if (times != null) {
                    qty = times.groupValues[1].toIntOrNull()
                    descriptionEnd = minOf(descriptionEnd, times.range.first)
                }
            }
            if (qty == null) {
                // "3 台 / 3 件 / 3 个"
                val unitQty = Regex("(\\d{1,6})\\s*[台件个](?!\\d)").find(rest)
                if (unitQty != null) {
                    qty = unitQty.groupValues[1].toIntOrNull()
                    descriptionEnd = minOf(descriptionEnd, unitQty.range.first)
                }
            }
            if (qty == null && !rest.contains("小计") && !rest.contains("合计")) {
                // 行尾整数（逗号/制表/空格分隔的粘贴文本：物料,描述,数量）。
                // 小计/合计的总数不是本行数量，绝不挂到最后一行。
                val tail = Regex("(\\d{1,6})\\s*$").find(rest)
                if (tail != null && rest.substring(0, tail.range.first).isNotBlank()) {
                    val tailNum = tail.groupValues[1]
                    if (tailNum.length == 4 && location.isEmpty()) {
                        // 行尾 4 位数是仓位不是数量（"物料 2 2122" PCS 丢了时）：
                        // 它前面的纯整数才是数量。旧版把 2122 当数量，
                        // 共识里与其它帧的 2 打架，数量被清成空、2 串进描述。
                        location = tailNum
                        val beforeTail = rest.substring(0, tail.range.first)
                        val prev = Regex("(\\d{1,3})\\s*$").find(beforeTail)
                        if (prev != null) {
                            qty = prev.groupValues[1].toIntOrNull()?.takeIf { it >= 1 }
                            descriptionEnd = minOf(descriptionEnd, prev.range.first)
                        } else {
                            descriptionEnd = minOf(descriptionEnd, tail.range.first)
                        }
                    } else {
                        qty = tailNum.toIntOrNull()
                        descriptionEnd = minOf(descriptionEnd, tail.range.first)
                    }
                }
            }

            var description = rest.substring(0, descriptionEnd.coerceIn(0, rest.length))
                .trim(' ', '\t', ',', '，', ';', '；', '|', ':', '：', '-')
                .replace(Regex("\\s+"), " ")
            // 纯数字描述是数量/仓位串进了描述列（如 "2"、"2122"），不是描述，置空
            if (description.isNotEmpty() && description.all { it.isDigit() || it == ' ' }) {
                description = ""
            }
            return Line(material, description, qty ?: 0, location)
        }
    }
}
