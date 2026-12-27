package com.anglesgirl.labelscanner.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** 2026-12-27 真机：条码 SN CG3Q001227 被 OCR 残缺读数 CG3Q00 覆盖。条码优先，OCR 只补缺。 */
class LabelParserBarcodeSerialTest {

    private val barcodes = listOf("6936358012508", "CG3Q001227")
    private val ocr = "301080115001\n2021-09-02\nSN: CG3Q00"

    @Test
    fun truncatedOcrSerialDoesNotOverwriteBarcodeSerial() {
        val r = LabelParser.parse(barcodes, ocr)
        assertEquals("CG3Q001227", r.serialNumber)
        assertEquals("301080115001", r.materialCode)
        assertEquals("20210902", r.productionDate)
        assertEquals("6936358012508", r.ean69)
    }

    @Test
    fun ocrSerialStillFillsWhenBarcodeMissing() {
        val r = LabelParser.parse(listOf("6936358012508"), "301080115001\n2021-09-02\nSN: CG3Q001227")
        assertEquals("CG3Q001227", r.serialNumber)
    }

    @Test
    fun differentOcrSerialDoesNotOverwriteBarcodeSerial() {
        val r = LabelParser.parse(barcodes, "301080115001\n2021-09-02\nSN: ZZ999999")
        assertEquals("CG3Q001227", r.serialNumber)
    }
}
