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
        // 共识补的两台后来本台实测到异日期：本台实测推翻共识（强证据），
        // 共识标记消失；组内已混日期，其余不再传播。
        val rival = listOf(
            pv("CY4LV000RG", 600f, 200f), pv("2026-11-15", 600f, 500f),
            pv("CY4LV000WQ", 850f, 200f), pv("2026-11-15", 850f, 500f),
        )
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, emptyList(), rival, 1000, 1000, 2000L + it * 400) }
        assertEquals(0, s.boardDateCount)
        assertEquals("20261115", s.units.first { it.sn.endsWith("RG") }.productionDate)
        assertTrue(!s.units.first { it.sn.endsWith("RG") }.dateWeak)
        assertEquals(4, s.completeCount)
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
        assertTrue(s.units[0].dateSingleVote) // 一票定标弱证据，黄标待核
        assertTrue(s.units[0].dateWeak)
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

    /** 票池按台计数（vc66）：第一台停三帧刷三票也只算一台，
     *  不够两台证据不传播整组（旧逻辑两帧就封口）。 */
    @Test
    fun boardPoolCountsPerUnitNotPerFrame() {
        val sns = listOf("CY4LV00015", "CY4LV000EX", "CY4LV000RG")
        val frame = sns.flatMapIndexed { i, sn ->
            listOf(pv(sn, 150f + i * 350, 300f), pv("301143200201", 150f + i * 350, 420f))
        }
        var s = BoardScanState()
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        val ocr = listOf(pv("CY4LV00015", 150f, 200f), pv("2026-12-01", 150f, 500f))
        repeat(3) { s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocr, 1000, 1000, 1000L + it * 400) }
        assertEquals(1, s.boardDateVotes["20261201"]) // 三帧只计一台
        assertEquals("20261201", s.units.first { it.sn.endsWith("15") }.productionDate)
        assertTrue(!s.units.first { it.sn.endsWith("15") }.dateWeak) // 本台三票强证据
        assertEquals(0, s.boardDateCount) // 其余台没被一台刷票传播
        assertTrue(s.units.filter { !it.sn.endsWith("15") }.all { it.productionDate.isEmpty() })
    }

    /** 混日期不整组误补（vc66）：同物料已有台定下异日期，
     *  未定台不接受共识填第一种日期。 */
    @Test
    fun mixedDatesDoNotPropagateToWholeGroup() {
        val sns = listOf("CY4LV00015", "CY4LV000EX", "CY4LV000RG", "CY4LV000WQ")
        val frame = sns.flatMapIndexed { i, sn ->
            listOf(pv(sn, 100f + i * 250, 300f), pv("301143200201", 100f + i * 250, 420f))
        }
        var s = BoardScanState()
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        // 两台日期 A、一台日期 B（各两票强证据），第四台未测。
        val ocrA = listOf(
            pv("CY4LV00015", 100f, 200f), pv("2026-12-01", 100f, 500f),
            pv("CY4LV000EX", 350f, 200f), pv("2026-12-01", 350f, 500f),
        )
        val ocrB = listOf(pv("CY4LV000RG", 600f, 200f), pv("2026-11-15", 600f, 500f))
        repeat(2) { i ->
            s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocrA, 1000, 1000, 1000L + i * 400)
            s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocrB, 1000, 1000, 1200L + i * 400)
        }
        assertEquals("20261115", s.units.first { it.sn.endsWith("RG") }.productionDate)
        assertEquals("", s.units.first { it.sn.endsWith("WQ") }.productionDate)
        assertEquals(0, s.boardDateCount)
    }

    /** rival 待确认不传播（vc66）：本台两日期候选竞争时共识不抹待确认；
     *  无 rival 的同组台照常传播（不是一刀切关共识）。 */
    @Test
    fun rivalPendingUnitNotOverwrittenByConsensus() {
        val sns = listOf("CY4LV00015", "CY4LV000EX", "CY4LV000RG", "CY4LV000WQ")
        val frame = sns.flatMapIndexed { i, sn ->
            listOf(pv(sn, 100f + i * 250, 300f), pv("301143200201", 100f + i * 250, 420f))
        }
        var s = BoardScanState()
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        // 前两台日期 A 定下；第三台先测到 B 一票、再测到 A 一票打平待确认。
        val ocrA = listOf(
            pv("CY4LV00015", 100f, 200f), pv("2026-12-01", 100f, 500f),
            pv("CY4LV000EX", 350f, 200f), pv("2026-12-01", 350f, 500f),
        )
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, emptyList(), ocrA, 1000, 1000, 1000L + it * 400) }
        s = BoardScanClassifier.accumulateFrame(s, emptyList(),
            listOf(pv("CY4LV000RG", 600f, 200f), pv("2026-11-15", 600f, 500f)), 1000, 1000, 2000L)
        s = BoardScanClassifier.accumulateFrame(s, emptyList(),
            listOf(pv("CY4LV000RG", 600f, 200f), pv("2026-12-01", 600f, 500f)), 1000, 1000, 2400L)
        val rival = s.units.first { it.sn.endsWith("RG") }
        assertEquals("", rival.productionDate) // 共识没抹掉 rival 待确认
        assertTrue("date" in rival.pendingFields)
        assertTrue(!rival.dateFromBoard)
        // 第四台无 rival：共识照常补并标弱。
        val blank = s.units.first { it.sn.endsWith("WQ") }
        assertEquals("20261201", blank.productionDate)
        assertTrue(blank.dateFromBoard && blank.dateWeak)
    }

    /** 69 碎片假料不填（2026-12-25 真机）：6 台同真料 301107200901、
     *  69=6936358067058，2 台物料被 69 尾段拼的 950558067058 抢占。
     *  假料与 69 共享尾段 8067058，不投票；真料照常定。 */
    @Test
    fun eanFragmentMaterialRejected() {
        val sns = listOf("CV5SV01ULB", "CV5SV01UAQ", "CV5SV01UPP")
        val frame = sns.flatMapIndexed { i, sn ->
            listOf(
                pv(sn, 150f + i * 350, 300f),
                pv("301107200901", 150f + i * 350, 420f),
                pv("6936358067058", 150f + i * 350, 500f),
                pv("950558067058", 150f + i * 350, 580f),
            )
        }
        var s = BoardScanState()
        repeat(3) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        assertTrue(s.units.all { it.materialCode == "301107200901" })
        assertTrue(s.units.all { it.ean69 == "6936358067058" })
    }

    /** 只有假料候选、69 后到：历史票里的碎片假料剔除，物料待确认不填错；
     *  后来真料两票定下。 */
    @Test
    fun eanFragmentOnlyStaysPendingUntilRealMaterial() {
        val sn = pv("CV5SV01UPP", 500f, 300f)
        var s = BoardScanState()
        repeat(2) {
            s = BoardScanClassifier.accumulateFrame(
                s, listOf(sn, pv("950558067058", 500f, 450f)), emptyList(), 1000, 1000, it * 400L
            )
        }
        // 69 还没出现时冒名码按单码标签行为暂定；69 一到即认出碎片降待确认。
        s = BoardScanClassifier.accumulateFrame(
            s, listOf(sn, pv("6936358067058", 500f, 520f)), emptyList(), 1000, 1000, 1000L
        )
        assertEquals("", s.units[0].materialCode)
        assertTrue("material" in s.units[0].pendingFields)
        repeat(2) {
            s = BoardScanClassifier.accumulateFrame(
                s, listOf(sn, pv("301107200901", 500f, 450f)), emptyList(), 1000, 1000, 2000L + it * 400
            )
        }
        assertEquals("301107200901", s.units[0].materialCode)
    }

    /** 整板多数守卫：4 台真料 + 2 台非 01 冒名料（与 69 无重合也降待确认）；
     *  少数台是标准异料（真混板）不动。 */
    @Test
    fun majorityGuardDemotesMinorityImpostorOnly() {
        val sns = listOf("CV5SV01ULB", "CV5SV01UAQ", "CV5SV01UPP", "CV5SV01RFU", "CV5SV01MD9", "CV5SV01UL0")
        val mats = listOf("301107200901", "301107200901", "950558067058", "301107200901", "301107200901", "201051004101")
        val frame = sns.flatMapIndexed { i, sn ->
            listOf(pv(sn, 100f + i * 160, 300f), pv(mats[i], 100f + i * 160, 420f))
        }
        var s = BoardScanState()
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        val impostor = s.units.first { it.sn == "CV5SV01UPP" }
        assertEquals("", impostor.materialCode)
        assertTrue("material" in impostor.pendingFields)
        assertEquals("201051004101", s.units.first { it.sn == "CV5SV01UL0" }.materialCode)
        assertEquals(4, s.units.count { it.materialCode == "301107200901" })
    }

    /** 一票误读可覆盖（vc66）：一票错日期后实测对日期一票打平退待确认、
     *  再一票反超定强证据，不封口。 */
    @Test
    fun singleVoteDateOverturnedByLaterEvidence() {
        val frame = listOf(pv("CY4LV00015", 500f, 400f), pv("301143200201", 500f, 550f))
        var s = BoardScanState()
        repeat(2) { s = BoardScanClassifier.accumulateFrame(s, frame, emptyList(), 1000, 1000, it * 400L) }
        // 21 误读成 27，一票定下但标弱。
        s = BoardScanClassifier.accumulateFrame(s, emptyList(),
            listOf(pv("CY4LV00015", 500f, 200f), pv("2026-12-27", 500f, 650f)), 1000, 1000, 1000L)
        assertEquals("20261227", s.units[0].productionDate)
        assertTrue(s.units[0].dateSingleVote)
        // 后续实测 21 一票：打平退回待确认，错日期不封口。
        s = BoardScanClassifier.accumulateFrame(s, emptyList(),
            listOf(pv("CY4LV00015", 500f, 200f), pv("2026-12-21", 500f, 650f)), 1000, 1000, 1400L)
        assertEquals("", s.units[0].productionDate)
        assertTrue("date" in s.units[0].pendingFields)
        // 再测 21 一票反超：定对且强证据。
        s = BoardScanClassifier.accumulateFrame(s, emptyList(),
            listOf(pv("CY4LV00015", 500f, 200f), pv("2026-12-21", 500f, 650f)), 1000, 1000, 1800L)
        assertEquals("20261221", s.units[0].productionDate)
        assertTrue(!s.units[0].dateWeak)
    }
}
