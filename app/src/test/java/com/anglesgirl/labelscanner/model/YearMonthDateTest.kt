package com.anglesgirl.labelscanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 年月日期（2026-12-22 真机：标签日期只有年月 2026-12，识别成 28260101）。
 * 年月补 01 当 1 号；年份只认 202x，282x（OCR 把 0 读成 8）纠回 202x；
 * 直播（BoxScanClassifier）与拍照（BoxParser/LabelParser）同规则。
 */
class YearMonthDateTest {

    @Test
    fun yearMonthFillsDay01AllPaths() {
        // 直播整箱
        val s = BoxScanClassifier.accumulate(
            BoxScanState(), emptyList(), listOf("生产日期 2026-12"),
        )
        assertEquals("20261201", s.productionDate)
        // 拍照单箱
        assertEquals("20261201", BoxParser.parse(emptyList(), "DATE\n2026-12").productionDate)
        assertEquals("20261201", BoxParser.parse(emptyList(), "2026-12").productionDate)
        // 单条
        assertEquals("date" to "20261201", LabelParser.classify("2026-12"))
        assertEquals("20261201", LabelParser.parse(emptyList(), "生产日期: 2026-12").productionDate)
        assertEquals("20261201", LabelParser.extractDateInline("MFG 2026/12"))
    }

    @Test
    fun ocrYear282xCorrectedTo202x() {
        val s = BoxScanClassifier.accumulate(
            BoxScanState(), emptyList(), listOf("2026-12".replace("2026", "2826")),
        )
        assertEquals("20261201", s.productionDate)
        assertEquals("20261201", BoxParser.parse(emptyList(), "DATE 2826-12").productionDate)
        assertEquals("date" to "20261201", LabelParser.classify("2826-12"))
        assertEquals("date" to "20260101", LabelParser.classify("28260101"))
    }

    @Test
    fun implausibleYearRejectedNotFilled() {
        val s = BoxScanClassifier.accumulate(
            BoxScanState(), emptyList(), listOf("1999-12", "2035-01-15"),
        )
        assertEquals("", s.productionDate)
        assertNull(LabelParser.classify("1999-12"))
        assertNull(LabelParser.classify("2035-01-15"))
    }

    @Test
    fun qtyNinePcsParsesFirstOcrRound() {
        // 2026-12-22 真机 9 PCS 数量识别很久：解析本身一轮就该定，
        // 慢在 OCR 节流/被解码线程饿死（LiveScanActivity 已改 400ms+门外跑）。
        for (line in listOf("QTY. 9 PCS", "9 PCS", "数量 9", "数量:9 PCS", "QTY 9")) {
            val s = BoxScanClassifier.accumulate(BoxScanState(), emptyList(), listOf(line))
            assertEquals(line, 9, s.qty)
        }
    }

    @Test
    fun fakeCandidateFirstDoesNotBlockRealDate() {
        // 行内先出现假年月（年份不合理），后面的真年月仍要取到。
        assertEquals("20261201", LabelParser.extractDateInline("1234-56 2026-12"))
        val s = BoxScanClassifier.accumulate(
            BoxScanState(), emptyList(), listOf("1234-56 2026-12"),
        )
        assertEquals("20261201", s.productionDate)
        assertEquals(
            "20261201",
            BoxParser.parse(emptyList(), "DATE 1234-56 2026-12").productionDate,
        )
    }
}
