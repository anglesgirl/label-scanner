package com.anglesgirl.labelscanner.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pantum CP2200DW 单台标签（2026-12-23 实图离线解码）：
 * 物料=左上贴纸 301200211001，SN=Serial Number 行 150031513CC9N，
 * 型号 CP2200DW，日期 2023-04-11，69=6936358014960。
 * 零件号 303020097301 / Supplier 40NP221 / MAC B46DC222C611 /
 * 内部码 40NP221150031513CC9N 绝不能误填（真机实测 MAC 被填成 SN）。
 * 条码带 Code39 前缀：1P零件号、S序列号、P供应商、4L产地，DM 为复合段。
 */
class LabelParserPantumTest {

    private val barcodes = listOf(
        "301200211001", "6936358014960", "1P303020097301", "S150031513CC9N",
        "P40NP221", "4LCN", "B46DC222C611",
        "P40NP221\$S150031513CC9N\$4LCN\$23SB46DC222C611\$",
    )
    private val ocr = """
        Pantum CP2200DW
        零件号 / Part Number (1P) 303020097301
        Supplier Part Number (P) 40NP221
        序列号 / Serial Number (S) 150031513CC9N
        MAC地址 / MAC Address B4:6D:C2:22:C6:11
        仅供应商内部使用 / For Supplier Internal Use Only 40NP221150031513CC9N
        2023-04-11
    """.trimIndent()

    @Test
    fun fullLabelParsesStickerMaterialAndSerialLine() {
        val r = LabelParser.parse(barcodes, ocr)
        assertEquals("301200211001", r.materialCode)
        assertEquals("150031513CC9N", r.serialNumber)
        assertEquals("CP2200DW", r.model)
        assertEquals("20230411", r.productionDate)
        assertEquals("6936358014960", r.ean69)
    }

    @Test
    fun macBarcodeNeverBecomesSerialInPrefixContext() {
        // S 条码没解出的帧：MAC/内部码也不许顶 SN，宁可留空等 Serial 行。
        val r = LabelParser.parse(
            listOf("301200211001", "1P303020097301", "B46DC222C611", "40NP221150031513CC9N"),
            "Pantum CP2200DW\n2023-04-11",
        )
        assertEquals("", r.serialNumber)
        assertEquals("301200211001", r.materialCode)
    }

    @Test
    fun serialLineOcrFillsWhenBarcodeMissing() {
        val r = LabelParser.parse(listOf("B46DC222C611"), ocr)
        assertEquals("150031513CC9N", r.serialNumber)
    }

    @Test
    fun partNumberOcrLineDoesNotStealMaterial() {
        val r = LabelParser.parse(emptyList(), ocr + "\n301200211001")
        assertEquals("301200211001", r.materialCode)
        assertEquals("150031513CC9N", r.serialNumber)
    }

    @Test
    fun boardRegistersOnlyPrefixedSerial() {
        fun pv(v: String, x: Float, y: Float) = PositionedValue(v, x, y)
        val frame = listOf(
            pv("S150031513CC9N", 500f, 300f), pv("B46DC222C611", 500f, 450f),
            pv("1P303020097301", 300f, 200f), pv("301200211001", 200f, 150f),
            pv("6936358014960", 700f, 200f),
        )
        val ocrLines = listOf(pv("Pantum CP2200DW", 500f, 550f), pv("2023-04-11", 500f, 650f))
        var s = BoardScanState()
        repeat(2) { i ->
            s = BoardScanClassifier.accumulateFrame(s, frame, ocrLines, 1000, 1000, i * 400L)
        }
        assertEquals(1, s.units.size)
        assertEquals("150031513CC9N", s.units[0].sn)
        assertEquals("301200211001", s.units[0].materialCode)
        assertEquals("20230411", s.units[0].productionDate)
        assertEquals("CP2200DW", s.units[0].model)
        assertEquals("6936358014960", s.units[0].ean69)
    }
}
