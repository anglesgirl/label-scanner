package com.anglesgirl.labelscanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 整板按台关联判定：每台物料/日期独立，不确定留待确认不误填。 */
class BoardScanClassifierTest {

    private fun pv(v: String, x: Float, y: Float) = PositionedValue(v, x, y)

    /** 两台同帧、物料日期都不同：就近关联，两帧投票定下，互不串台。 */
    @Test
    fun twoUnitsDifferentMaterialAndDate() {
        val frame = listOf(
            pv("SCAG2529704B31", 200f, 300f), pv("201051004101", 200f, 420f),
            pv("SCAG2529704B32", 800f, 300f), pv("301061026101", 800f, 420f),
        )
        val ocr = listOf(
            pv("SCAG2529704B31", 200f, 200f), pv("2026-12-01", 200f, 500f),
            pv("SCAG2529704B32", 800f, 200f), pv("2026-11-15", 800f, 500f),
        )
        var s = BoardScanState()
        repeat(2) { i ->
            s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, i * 400L)
            s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocr, 1000, 1000, i * 400L + 100)
        }
        assertEquals(2, s.units.size)
        val a = s.units.first { it.sn.endsWith("B31") }
        val b = s.units.first { it.sn.endsWith("B32") }
        assertEquals("201051004101", a.materialCode)
        assertEquals("20261201", a.productionDate)
        assertEquals("301061026101", b.materialCode)
        assertEquals("20261115", b.productionDate)
        assertEquals(2, s.completeCount)
    }

    /** 一帧只有一票：不定字段、标待确认（OCR 小共识/关联投票都要 ≥2）。 */
    @Test
    fun singleVoteStaysPending() {
        val frame = listOf(pv("SCAG2529704B31", 500f, 400f), pv("201051004101", 500f, 550f))
        val s = BoardScanClassifier.accumulateFrame(
            BoardScanState(), frame, emptyList(), 1000, 1000, 0L
        )
        assertEquals(1, s.units.size)
        assertEquals("", s.units[0].materialCode)
        assertTrue("material" in s.units[0].pendingFields)
    }

    /** 候选与两台等距：分不清归哪台，一票不投，字段留空不猜。 */
    @Test
    fun equidistantCandidateNotAssigned() {
        val frame = listOf(
            pv("SCAG2529704B31", 200f, 300f),
            pv("SCAG2529704B32", 800f, 300f),
            pv("201051004101", 500f, 300f),
        )
        var s = BoardScanState()
        repeat(3) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        assertTrue(s.units.all { it.materialCode.isEmpty() && it.pendingFields.isEmpty() })
    }

    /** SN 前缀自证物料：一次收台即定，不等投票；纯数字 SN 前缀尾 00 不自证。 */
    @Test
    fun snPrefixIntrinsicMaterial() {
        val frame = listOf(
            pv("201051004101AA0601", 300f, 300f),
            pv("111032840300334", 700f, 300f),
        )
        val s = BoardScanClassifier.accumulateFrame(
            BoardScanState(), frame, emptyList(), 1000, 1000, 0L
        )
        // 纯数字长码 classify 不是 sn（无字母），不收台
        assertEquals(1, s.units.size)
        assertEquals("201051004101", s.units[0].materialCode)
    }

    /** 两值票数打平退回待确认；一方反超严格最高才改判。 */
    @Test
    fun tieStaysPendingUntilStrictTop() {
        val sn = pv("SCAG2529704B31", 500f, 400f)
        val matA = listOf(sn, pv("201051004101", 500f, 550f))
        val matB = listOf(sn, pv("301061026101", 500f, 550f))
        var s = BoardScanState()
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, matA, emptyList(), 1000, 1000, it * 400L) }
        assertEquals("201051004101", s.units[0].materialCode)
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, matB, emptyList(), 1000, 1000, 1000L + it * 400) }
        assertEquals("", s.units[0].materialCode)
        assertTrue("material" in s.units[0].pendingFields)
        s = BoardScanClassifier.accumulateFrame(s, matB, emptyList(), 1000, 1000, 2000L)
        assertEquals("301061026101", s.units[0].materialCode)
    }

    /** 真机场景：同物料多台、只有 2 台日期关联定下，其余靠整板共识补并标记。 */
    @Test
    fun boardDateConsensusPropagatesWithinSameMaterial() {
        val sns = listOf("CY4LV00015", "CY4LV000EX", "CY4LV000RG", "CY4LV000WQ")
        val frame = sns.flatMapIndexed { i, sn ->
            listOf(pv(sn, 100f + i * 250, 300f), pv("301143200201", 100f + i * 250, 420f))
        }
        val ocr = listOf(
            pv("CY4LV00015", 100f, 200f), pv("2026-12-01", 100f, 500f),
            pv("CY4LV000EX", 350f, 200f), pv("2026-12-01", 350f, 500f),
        )
        var s = BoardScanState()
        repeat(2) { i ->
            s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, i * 400L)
            s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocr, 1000, 1000, i * 400L + 100)
        }
        assertEquals(4, s.completeCount)
        assertTrue(s.units.all { it.productionDate == "20261201" })
        assertEquals(2, s.boardDateCount)
        // 票池被异日期冲破 80%：共识撤回，传播的日期退回待确认。
        val rival = listOf(pv("2026-11-15", 100f, 800f), pv("2026-11-15", 500f, 800f))
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, emptyList(), rival, 1000, 1000, 2000L + it * 400) }
        assertEquals(0, s.boardDateCount)
        assertEquals(2, s.completeCount)
    }

    /** 日期一票定：无 rival 时一轮 OCR 即定日期（整板日期提速 vc64）；
     *  rival 打平退回待确认。物料仍要 ≥2 票。 */
    @Test
    fun dateSingleVoteDecides() {
        val frame = listOf(pv("CY4LV00015", 500f, 400f), pv("301143200201", 500f, 550f))
        var s = BoardScanClassifier.accumulateFrame(
            BoardScanState(), frame, emptyList(), 1000, 1000, 0L
        )
        s = BoardScanClassifier.accumulateFrame(
            s, emptyList(),
            listOf(pv("CY4LV00015", 500f, 200f), pv("2026-12-01", 500f, 650f)),
            1000, 1000, 100L,
        )
        assertEquals("20261201", s.units[0].productionDate)
        assertEquals("", s.units[0].materialCode) // 物料一票仍待确认
        // rival 日期一票打平 → 退回待确认不误填
        s = BoardScanClassifier.accumulateFrame(
            s, emptyList(),
            listOf(pv("CY4LV00015", 500f, 200f), pv("2026-11-15", 500f, 650f)),
            1000, 1000, 200L,
        )
        assertEquals("", s.units[0].productionDate)
        assertTrue("date" in s.units[0].pendingFields)
    }

    /** 共识一轮传播：同物料 4 台，一轮 OCR 读到 2 台日期即补齐其余（vc64）。 */
    @Test
    fun boardDateConsensusOneRound() {
        val sns = listOf("CY4LV00015", "CY4LV000EX", "CY4LV000RG", "CY4LV000WQ")
        val frame = sns.flatMapIndexed { i, sn ->
            listOf(pv(sn, 100f + i * 250, 300f), pv("301143200201", 100f + i * 250, 420f))
        }
        var s = BoardScanState()
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        val ocr = listOf(
            pv("CY4LV00015", 100f, 200f), pv("2026-12-01", 100f, 500f),
            pv("CY4LV000EX", 350f, 200f), pv("2026-12-01", 350f, 500f),
        )
        s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocr, 1000, 1000, 1000L)
        assertEquals(4, s.completeCount)
        assertEquals(2, s.boardDateCount)
    }

    /** OCR 把 SN 的 1 读成 I 也能当锚点，同行日期不丢。 */
    @Test
    fun fuzzySnAnchorAndSameLineDate() {
        val frame = listOf(pv("CY4LV00015", 500f, 400f), pv("301143200201", 500f, 550f))
        val ocr = listOf(pv("CY4LV000I5 2026-12-01", 500f, 200f))
        var s = BoardScanState()
        repeat(2) { i ->
            s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, i * 400L)
            s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocr, 1000, 1000, i * 400L + 100)
        }
        assertEquals("20261201", s.units[0].productionDate)
    }
}
