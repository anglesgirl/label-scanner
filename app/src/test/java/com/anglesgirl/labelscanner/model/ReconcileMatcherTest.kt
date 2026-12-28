package com.anglesgirl.labelscanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 对单匹配纯逻辑：计入 / 重复 / 单外 / 超量 / 缺字段 / 撤销 / 完成判定 / 文本导入。 */
class ReconcileMatcherTest {

    private fun matcher() = ReconcileMatcher(
        listOf(
            ReconcileMatcher.Line("301107200901", "打印机A", 2, "3511"),
            ReconcileMatcher.Line("301603100201", "打印机B", 1, "3511"),
        )
    )

    @Test
    fun acceptsUnitIntoMatchingLine() {
        val m = matcher()
        val r = m.scan("301107200901", "SN001")
        assertEquals(ReconcileMatcher.Outcome.ACCEPTED, r.outcome)
        assertEquals(0, r.lineIndex)
        assertEquals(1, r.remainingOnLine)
        assertEquals(1, m.receivedOnLine(0))
        assertEquals(1, m.totalReceived)
        assertEquals(3, m.totalExpected)
        assertEquals(ReconcileMatcher.LineStatus.IN_PROGRESS, m.lineStatus(0))
        assertEquals(ReconcileMatcher.LineStatus.NOT_STARTED, m.lineStatus(1))
    }

    @Test
    fun tenDigitMaterialOnSlipMatchesTwelveDigitScan() {
        val m = ReconcileMatcher(listOf(ReconcileMatcher.Line("3011072009", "", 1)))
        assertEquals(ReconcileMatcher.Outcome.ACCEPTED, m.scan("301107200901", "SN1").outcome)
        assertTrue(m.isComplete)
    }

    @Test
    fun duplicateSerialRejected() {
        val m = matcher()
        assertTrue(m.scan("301107200901", "SN001").accepted)
        // 同 SN 换物料也算重复（同一台不能计两次）
        val r = m.scan("301603100201", "sn001")
        assertEquals(ReconcileMatcher.Outcome.DUPLICATE_SN, r.outcome)
        assertEquals(1, m.totalReceived)
        assertEquals(0, m.receivedOnLine(1))
    }

    @Test
    fun materialNotInSlipRejected() {
        val m = matcher()
        val r = m.scan("999999999901", "SN009")
        assertEquals(ReconcileMatcher.Outcome.NOT_IN_SLIP, r.outcome)
        assertEquals(0, m.totalReceived)
    }

    @Test
    fun overQuantityRejectedWhenLineFull() {
        val m = matcher()
        m.scan("301603100201", "SN101")
        val r = m.scan("301603100201", "SN102")
        assertEquals(ReconcileMatcher.Outcome.OVER_QUANTITY, r.outcome)
        assertEquals(1, m.receivedOnLine(1))
        assertEquals(ReconcileMatcher.LineStatus.COMPLETE, m.lineStatus(1))
    }

    @Test
    fun sameMaterialMultipleLinesFillInOrder() {
        val m = ReconcileMatcher(
            listOf(
                ReconcileMatcher.Line("301107200901", "", 1, "3511"),
                ReconcileMatcher.Line("301107200901", "", 1, "3522"),
            )
        )
        assertEquals(0, m.scan("301107200901", "SN1").lineIndex)
        assertEquals(1, m.scan("301107200901", "SN2").lineIndex)
        assertEquals(ReconcileMatcher.Outcome.OVER_QUANTITY, m.scan("301107200901", "SN3").outcome)
        assertTrue(m.isComplete)
    }

    @Test
    fun missingMaterialOrSerialNotCounted() {
        val m = matcher()
        assertEquals(ReconcileMatcher.Outcome.MISSING_MATERIAL, m.scan("", "SN001").outcome)
        assertEquals(ReconcileMatcher.Outcome.MISSING_MATERIAL, m.scan("  ", "SN001").outcome)
        assertEquals(ReconcileMatcher.Outcome.MISSING_SN, m.scan("301107200901", "").outcome)
        assertEquals(0, m.totalReceived)
    }

    @Test
    fun undoRollsBackCountAndAllowsRescan() {
        val m = matcher()
        m.scan("301107200901", "SN001")
        m.scan("301107200901", "SN002")
        assertEquals(ReconcileMatcher.LineStatus.COMPLETE, m.lineStatus(0))
        val removed = m.undo("SN001")
        assertNotNull(removed)
        assertEquals(1, m.receivedOnLine(0))
        assertEquals(1, m.remainingOnLine(0))
        assertFalse(m.isComplete)
        // 撤销后同一台可重新计入；撤销不存在的 SN 返回 null
        assertTrue(m.scan("301107200901", "SN001").accepted)
        assertNull(m.undo("SN-不存在"))
    }

    @Test
    fun completeOnlyWhenAllLinesFull() {
        val m = matcher()
        assertFalse(m.isComplete)
        m.scan("301107200901", "SN001")
        m.scan("301107200901", "SN002")
        assertFalse(m.isComplete)
        assertEquals(listOf(1 to 1), m.missingLines())
        m.scan("301603100201", "SN101")
        assertTrue(m.isComplete)
        assertTrue(m.missingLines().isEmpty())
        // 空单不算完成
        assertFalse(ReconcileMatcher(emptyList()).isComplete)
    }

    @Test
    fun parseOcrTableText() {
        val text = """
            费用性退料申请单
            物料编码 物料描述 交货数量 单位 工厂 仓位
            203200048601 F-粉盒组件(K) 2 PCS 6013 3511
            203200048701 F-粉盒组件(C) 1 PCS 6013 3511
        """.trimIndent()
        val lines = ReconcileMatcher.parseText(text)
        assertEquals(2, lines.size)
        assertEquals("203200048601", lines[0].materialCode)
        assertEquals(2, lines[0].expected)
        assertEquals("3511", lines[0].location)
        assertTrue(lines[0].description.contains("粉盒"))
        assertEquals(1, lines[1].expected)
    }

    @Test
    fun parsePastedTextVariants() {
        val text = """
            301107200901 打印机A ×3
            301603100201,打印机B,2
            301200211001 打印机C 4台
            301143200201 打印机D
        """.trimIndent()
        val lines = ReconcileMatcher.parseText(text)
        assertEquals(4, lines.size)
        assertEquals(3, lines[0].expected)
        assertEquals(2, lines[1].expected)
        assertEquals("打印机B", lines[1].description)
        assertEquals(4, lines[2].expected)
        // 数量读不到留 0，预览手填，不猜
        assertEquals(0, lines[3].expected)
    }

    @Test
    fun parseReturnSlipUnitBeforeQty() {
        // 退料单列序：单位 PCS 在前、需求数量在 PCS 后、手写入库数、仓位。
        // 描述里的 220/2700/V1 不是数量；小计 38 不是最后一行数量。
        val text = """
            SAP费用性退料申请单
            1 301061006301 B1-P2509NW-国内-I-220-黑-22-2700-CD-V1-锁死 PCS 2 2 2122
            2 301061025101 B1-P2506W-国内-I-220-深灰-22-2700-新-V1-开放 PCS 6 6 2122
            25 301183000201 F3-CM2100ADN-国内-I-220-灰白-20-V3-锁死 PCS 2 2 2122
            小计 38
        """.trimIndent()
        val lines = ReconcileMatcher.parseText(text)
        assertEquals(3, lines.size)
        assertEquals(2, lines[0].expected)
        assertEquals(6, lines[1].expected)
        assertEquals(2, lines[2].expected)
        assertEquals("2122", lines[0].location)
    }

    @Test
    fun consensusQtyNeedsRepeatAgreement() {
        fun frame(q1: Int, q2: Int) = listOf(
            ReconcileMatcher.Line("301061006301", expected = q1),
            ReconcileMatcher.Line("301061025101", expected = q2),
        )
        // 数量两帧一致才定；打平留 0
        val lines = ReconcileMatcher.consensus(
            listOf(frame(2, 6), frame(2, 1), frame(3, 6)),
        )
        assertEquals(2, lines.size)
        assertEquals(2, lines[0].expected) // 2,2,3 → 2
        assertEquals(6, lines[1].expected) // 6,1,6 → 6
        val tie = ReconcileMatcher.consensus(listOf(frame(2, 6), frame(3, 6)))
        assertEquals(0, tie[0].expected) // 2 vs 3 打平不猜
        assertEquals(6, tie[1].expected)
        // 只在一帧出现的行不收（可能是误读假行）
        val withGhost = ReconcileMatcher.consensus(
            listOf(
                frame(2, 6) + ReconcileMatcher.Line("301999999901", expected = 1),
                frame(2, 6),
            ),
        )
        assertEquals(2, withGhost.size)
    }

    @Test
    fun parseFragmentedOcrFallsBackToTableParser() {
        // 物料与数量被 OCR 切到不同行：逐行解析读不到数量时回落切段解析
        val text = "203200048601 粉盒组件\n267 PCS 6013 3511 2026/11/23\n" +
            "203200048701 粉盒组件C\n178 PCS 6013 3511 2026/11/23"
        val lines = ReconcileMatcher.parseText(text)
        assertEquals(2, lines.size)
        assertEquals(267, lines[0].expected)
        assertEquals(178, lines[1].expected)
        assertEquals("3511", lines[0].location)
    }
}
