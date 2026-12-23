package com.anglesgirl.labelscanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扫整箱（BoxScanClassifier）的双码规则与 VA 型 SN 聚类
 * （2026-11-17 奔图外箱标签 MODEL CPJ3000，与 BoxParser 同规则）。
 */
class BoxScanClassifierDualTest {

    private val vaSns = listOf(
        "VA1RV000LY", "VA1RV000JC", "VA1RV000WH", "VA1RV000VN",
        "VA1RV000H9", "VA1RV000HP", "VA1RV000U2", "VA1RV000U7",
    )

    @Test
    fun dualLabel_stickerWins_snClusteredByFirst8Chars_boxIsPmCode() {
        val barcodes = listOf("308649300001", "6936358094955") + vaSns + listOf("PM016NP10054022")
        val ocrLines = listOf(
            "MODEL", "CPJ3000", "QTY.", "8 PCS",
            "SAP. 301603100201", "C/NO", "N16401",
            "DATE", "2026.11.17", "308649300001",
        )

        val s = BoxScanClassifier.accumulate(BoxScanState(), barcodes, ocrLines)

        assertEquals("308649300001", s.materialCode)
        assertEquals("301603100201", s.secondMaterialCode)
        assertEquals(8, s.qty)
        // VA1RV000xx 只共享前 8 位，前 10 位分组永远成不了批，必须走前 8 位兜底。
        assertEquals(8, s.serialNumbers.size)
        assertTrue(s.serialNumbers.containsAll(vaSns))
        assertEquals("PM016NP10054022", s.boxCode)
        assertEquals("20261117", s.productionDate)
        assertTrue(s.isComplete)
    }

    @Test
    fun dualLabel_printedSapSeenFirst_barcodeLaterStillWins() {
        // 早先帧 OCR 先把印制 SAP 定进物料框，后来帧贴纸条码扫出来：D 列改成贴纸码。
        val ocrOnly = BoxScanClassifier.accumulate(
            BoxScanState(), emptyList(),
            listOf("SAP. 301603100201", "QTY.", "8 PCS"),
        )
        assertEquals("301603100201", ocrOnly.materialCode)
        assertEquals("", ocrOnly.secondMaterialCode)

        val s = BoxScanClassifier.accumulate(
            ocrOnly,
            listOf("308649300001", "6936358094955") + vaSns + listOf("PM016NP10054022"),
            listOf("DATE", "2026.11.17"),
        )

        assertEquals("308649300001", s.materialCode)
        assertEquals("301603100201", s.secondMaterialCode)
        assertEquals(8, s.serialNumbers.size)
        assertTrue(s.isComplete)
    }

    @Test
    fun singleLabel_unchanged_noSecondCode() {
        val s = BoxScanClassifier.accumulate(
            BoxScanState(),
            listOf("201071000501", "SCAG2529704B3", "SCAG2529704B4", "CA70565P10013014"),
            listOf("SAP. 201071000501", "QTY. 2 PCS", "2025-09-17"),
        )

        assertEquals("201071000501", s.materialCode)
        assertEquals("", s.secondMaterialCode)
        assertEquals(2, s.qty)
        assertEquals(listOf("SCAG2529704B3", "SCAG2529704B4"), s.serialNumbers)
        assertEquals("CA70565P10013014", s.boxCode)
        assertTrue(s.isComplete)
    }

    @Test
    fun tl410x_crossFrameAccumulate_caBoxAndTenSn() {
        // 2026-12-19 TL-410X 真机：每帧只解出部分 SN，跨帧累计去重；
        // CA 箱号后到也要归箱号、不进 SN，未满 QTY 不算完成。
        val ocr = listOf("MODEL TL-410X", "QTY. 10 PCS", "SAP. 201051004101", "2022.07.27")
        var s = BoxScanClassifier.accumulate(
            BoxScanState(),
            listOf(
                "201051004101AA06T9", "201051004101AA06TF", "201051004101AA06TD",
                "201051004101AA06TB", "201051004101AA06TG", "6936358021142",
            ),
            ocr,
        )
        assertEquals(5, s.serialNumbers.size)
        assertEquals("", s.boxCode)
        assertTrue(!s.isComplete)

        s = BoxScanClassifier.accumulate(
            s,
            listOf(
                "201051004101AA06T6", "201051004101AA06T8", "201051004101AA06T9",
                "201051004101AA06TA", "201051004101AA06TC", "201051004101AA06TH",
                "CA70127P01303342",
            ),
            emptyList(),
        )
        assertEquals(10, s.serialNumbers.size)
        assertEquals("CA70127P01303342", s.boxCode)
        assertEquals("201051004101", s.materialCode)
        assertEquals("20220727", s.productionDate)
        assertTrue(s.isComplete)
    }

    @Test
    fun cpj3000_20261223_eightShortSn_dualSap() {
        // 2026-12-23 真机 CPJ3000：8 个短 SN（VA1RV001xx，只共享前 8 位
        // VA1RV001）右侧密集排列，整箱扫到 6/8 半天不齐——判定层没问题，
        // 是解码帧周期太长（见 LiveScanActivity 分阶段解码）。双 SAP：
        // 贴纸码 308649300001 进物料、印制 SAP 301603100201 进第二编码，
        // 用户确认没错，勿改判定。分两批累计模拟跨帧补齐。
        val sns = listOf(
            "VA1RV00168", "VA1RV0018B", "VA1RV0017G", "VA1RV0017N",
            "VA1RV0017P", "VA1RV0018G", "VA1RV0017U", "VA1RV0017L",
        )
        val ocr = listOf(
            "MODEL", "CPJ3000", "PO#", "XDA_P20260924001", "SO#", "5003099060",
            "QTY.", "8 PCS", "SAP.", "301603100201", "DATE", "2026.12.19",
        )
        var s = BoxScanClassifier.accumulate(
            BoxScanState(),
            listOf("308649300001", "6936358094955", "PM016DP10070061") + sns.take(6),
            ocr,
        )
        assertEquals(6, s.serialNumbers.size)
        assertTrue(!s.isComplete)
        s = BoxScanClassifier.accumulate(s, sns.drop(6), emptyList())
        assertEquals("308649300001", s.materialCode)
        assertEquals("301603100201", s.secondMaterialCode)
        assertEquals(8, s.serialNumbers.size)
        assertEquals("PM016DP10070061", s.boxCode)
        assertEquals("20261219", s.productionDate)
        assertTrue(s.isComplete)
    }

    @Test
    fun extractQty_fromOcrText() {
        assertEquals(8, BoxScanClassifier.extractQty("MODEL CPJ3000\nQTY. 8 PCS\nSAP. 301603100201"))
        assertEquals(8, BoxScanClassifier.extractQty("QTY.\n8 PCS"))
        assertEquals(0, BoxScanClassifier.extractQty("MODEL CPJ3000\nSAP. 301603100201"))
    }

    @Test
    fun poBarcode_sapFromSnPrefix_poNotMaterial() {
        // 2026-12-21 TL-410X 真机：PO 249522061601 与 SAP 201051004101 同为
        // 12 位末尾 01，PO 先到抢进物料框、真 SAP 被放弃。SN 前缀佐证定 SAP，
        // PO 不成立双码、第二编码为空。PO 行 OCR 与裸值都不能进物料。
        val s = BoxScanClassifier.accumulate(
            BoxScanState(),
            listOf(
                "249522061601", "6936358021142",
                "201051004101AA06T9", "201051004101AA06TA", "201051004101AA06TF",
                "CA70127P01303342",
            ),
            listOf("PO# 249522061601", "SAP. 201051004101", "QTY. 10 PCS", "2022.07.27"),
        )
        assertEquals("201051004101", s.materialCode)
        assertEquals("", s.secondMaterialCode)
        assertEquals(3, s.serialNumbers.size)
        assertEquals("CA70127P01303342", s.boxCode)
    }

    @Test
    fun poValueOnNextLine_notMaterial() {
        // PO# 字段名与值分行：下一行裸数字是 PO 值，不能以裸行身份进物料。
        val s = BoxScanClassifier.accumulate(
            BoxScanState(), emptyList(),
            listOf("PO#", "249522061601", "SAP.", "201051004101", "QTY. 10 PCS"),
        )
        assertEquals("201051004101", s.materialCode)
        assertEquals("", s.secondMaterialCode)
    }

    @Test
    fun boxScan_carriesEan69AndModel() {
        // vc57：整箱直播以前扫到 69 就丢弃、型号不抽，记录挂不上 69/型号。
        val s = BoxScanClassifier.accumulate(
            BoxScanState(),
            listOf("6936358021142", "CA70127P01303342",
                "201051004101AA06T9", "201051004101AA06TA"),
            listOf("MODEL", "TL-410X", "QTY. 2 PCS", "SAP. 201051004101"),
        )
        assertEquals("6936358021142", s.ean69)
        assertEquals("TL-410X", s.model)
        assertEquals("201051004101", s.materialCode)
    }

    @Test
    fun pureNumericSn_prefixNotMaterial() {
        // 2026-12-22 真机：SN 纯数字 15 位（111032840300334…），前 12 位
        // 111032840300 尾 00 被 SN 前缀规则当物料填进框。纯数字 SN 不作
        // 前缀佐证、尾数非 01 也不作物料；物料留空等真料号扫到，SN/箱号照常。
        val s = BoxScanClassifier.accumulate(
            BoxScanState(),
            listOf(
                "1110328403000063",
                "111032840300334", "111032840300335", "111032840300339",
                "111032840300340", "111032840300341", "111032840300342",
            ),
            listOf("QTY. 6 PCS", "2026.12.01"),
        )
        assertEquals("", s.materialCode)
        assertEquals("1110328403000063", s.boxCode)
        assertEquals(6, s.serialNumbers.size)
        assertEquals("20261201", s.productionDate)
    }
}
