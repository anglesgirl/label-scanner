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
            if (byLine.any { it.expected > 0 }) return byLine
            // 逐行一行数量都没读到（OCR 把物料与数量切到不同行）：
            // 回落按物料切段的表格解析，描述按物料从逐行结果里借。
            val table = SlipOcrParser.parseInboundTable(text)
            if (table.rows.none { (it.quantity ?: 0) > 0 }) return byLine
            val descByMaterial = byLine.associate { it.normalizedMaterial to it.description }
            return table.rows.map { row ->
                val material = SlipOcrParser.normalizeMaterial(row.materialCode)
                Line(
                    materialCode = material,
                    description = descByMaterial[material].orEmpty(),
                    expected = row.quantity ?: 0,
                    location = table.location,
                )
            }
        }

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
                val before = rest.substring(0, pcsIdx)
                val nums = Regex("\\d+").findAll(before).toList()
                val last = nums.lastOrNull()
                if (last != null) {
                    qty = last.value.toIntOrNull()?.takeIf { it in 1..999999 }
                    descriptionEnd = last.range.first
                } else {
                    descriptionEnd = pcsIdx
                }
                // PCS 后两个 4 位数 = 工厂、仓位（免费入库单列序）；只有一个 4 位数当仓位。
                val afterNums = Regex("\\d+").findAll(rest.substring(pcsIdx + 3))
                    .map { it.value }.filter { it.length == 4 }.toList()
                location = when {
                    afterNums.size >= 2 -> afterNums[1]
                    afterNums.size == 1 -> afterNums[0]
                    else -> ""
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
            if (qty == null) {
                // 行尾整数（逗号/制表/空格分隔的粘贴文本：物料,描述,数量）
                val tail = Regex("(\\d{1,6})\\s*$").find(rest)
                if (tail != null && rest.substring(0, tail.range.first).isNotBlank()) {
                    qty = tail.value.trim().toIntOrNull()
                    descriptionEnd = minOf(descriptionEnd, tail.range.first)
                }
            }

            val description = rest.substring(0, descriptionEnd.coerceIn(0, rest.length))
                .trim(' ', '\t', ',', '，', ';', '；', '|', ':', '：', '-')
                .replace(Regex("\\s+"), " ")
            return Line(material, description, qty ?: 0, location)
        }
    }
}
