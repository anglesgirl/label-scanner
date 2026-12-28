package com.anglesgirl.labelscanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 照片导入退料单串行回归（2026-12-28 真机截图 vc72）：
 * 描述整体下移一行、数量多行空、仓位错位。根因是旧版按中心 y 贪心分行
 * 行平均值链式漂移。锚点分配 + 倾斜修正后每行必须对位。
 */
class DocRowReconstructTest {

    private fun cell(text: String, x: Int, cy: Int, w: Int = 120, h: Int = 30) =
        DocRowReconstruct.Cell(text, x, cy - h / 2, x + w, cy + h / 2)

    @Test
    fun tiltedTableRowsDoNotShift() {
        // 3 行退料单，行距 60，照片倾斜：x 每 +100，y 下移 6（斜率 0.06）。
        // 右列（PCS/数量/仓位 x≈1100）比物料列低约 54px，接近一行行距——
        // 旧贪心分行会把右列吸进下一行。
        val rows = listOf(
            Triple("301123200501", "Q2-BM4200ODW", "2"),
            Triple("301123300401", "Q3-BM4200ADN", "1"),
            Triple("301123501401", "Q5-BM4303ADW", "1"),
        )
        val cells = mutableListOf<DocRowReconstruct.Cell>()
        rows.forEachIndexed { i, (mat, desc, qty) ->
            val baseY = 200 + i * 60
            fun yAt(x: Int) = baseY + ((x - 100) * 0.06).toInt()
            cells += cell(mat, 100, yAt(100), w = 200)
            cells += cell(desc, 400, yAt(400), w = 300)
            cells += cell("PCS", 900, yAt(900), w = 60)
            cells += cell(qty, 1000, yAt(1000), w = 30)
            cells += cell("2122", 1100, yAt(1100), w = 80)
        }
        // 列块顺序打乱（模拟 ML Kit 按列输出）
        val shuffled = cells.sortedBy { it.left }
        val text = DocRowReconstruct.reconstruct(shuffled)
        val lines = ReconcileMatcher.parseText(text)
        assertEquals(3, lines.size)
        assertEquals(listOf(2, 1, 1), lines.map { it.expected })
        assertTrue(lines.all { it.location == "2122" })
        assertTrue(lines[0].description.contains("BM4200ODW"))
        assertTrue(lines[1].description.contains("BM4200ADN"))
        assertTrue(lines[2].description.contains("BM4303ADW"))
    }

    @Test
    fun headerAndLooseCellsKept() {
        val cells = listOf(
            cell("SAP费用性退料申请单", 400, 60, w = 400),
            cell("301061006301", 100, 200, w = 200),
            cell("B1-P2509NW", 400, 200, w = 300),
            cell("PCS", 900, 200, w = 60),
            cell("2", 1000, 200, w = 30),
            cell("2122", 1100, 200, w = 80),
            cell("301061025101", 100, 260, w = 200),
            cell("B1-P2506W", 400, 260, w = 300),
            cell("PCS", 900, 260, w = 60),
            cell("6", 1000, 260, w = 30),
            cell("2122", 1100, 260, w = 80),
        )
        val text = DocRowReconstruct.reconstruct(cells)
        assertTrue(text.contains("退料申请单"))
        val lines = ReconcileMatcher.parseText(text)
        assertEquals(listOf(2, 6), lines.map { it.expected })
    }

    @Test
    fun parseTextMergesSegmentQtyAndCleansNumericDesc() {
        // 逐行只有第一行读到数量、第二行描述被数量串入：
        // 切段解析补第二行数量，纯数字描述置空（vc72 截图形态）
        val text = """
            301123200501 Q2-BM4200ODW PCS 2 2122
            301123300401 1 2122
        """.trimIndent()
        val lines = ReconcileMatcher.parseText(text)
        assertEquals(2, lines.size)
        assertEquals(2, lines[0].expected)
        // PCS 丢了：行尾 2122 是仓位，它前面的 1 是数量，描述不串数字
        assertEquals(1, lines[1].expected)
        assertEquals("2122", lines[1].location)
        assertEquals("", lines[1].description)
    }
}
