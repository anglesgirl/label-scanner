package com.anglesgirl.labelscanner.model

/**
 * 单据表格行重组（vc73）：ML Kit 原文常按列块输出，旧版按中心 y 贪心分行
 * 会链式漂移——行平均 y 随右列格子下移，下一行格子被吸进来，照片导入
 * 退料单出现描述整体下移一行、数量多行空、仓位错位（2026-12-28 真机截图）。
 *
 * 改法：物料编码格子作行锚（每行必有、同一列），其它格子按中心 y 分配给
 * 最近的锚行；先粗分配估照片倾斜斜率（残差/dx 中位数），修正后再分配一次，
 * 右列因倾斜下移也不会串到下一行。离锚太远的格子（表头/备注）单独成行保留。
 */
object DocRowReconstruct {

    data class Cell(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val cx: Double get() = (left + right) / 2.0
        val cy: Double get() = (top + bottom) / 2.0
        val h: Int get() = maxOf(bottom - top, 1)
    }

    private val MATERIAL_RE = Regex("(?<![0-9A-Za-z])[0-9OoQqSsLlIi|Zz]{10,12}(?![0-9A-Za-z])")

    private fun isAnchor(cell: Cell): Boolean =
        MATERIAL_RE.findAll(cell.text).any { m ->
            val norm = m.value.map {
                when (it) {
                    'O', 'o', 'Q', 'q' -> '0'
                    'S', 's' -> '5'
                    'l', 'I', 'i', '|' -> '1'
                    'Z', 'z' -> '2'
                    else -> it
                }
            }.joinToString("")
            norm.length in 10..12 && norm.all { it.isDigit() }
        }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /**
     * 格子 → 行式文本。锚行按 y 排序、行内按 x 排序；非锚行（表头等）
     * 按自身 y 插入对应位置。锚不足 2 个时回落按 y 分行（固定行首参照，
     * 不用会漂移的平均值）。
     */
    fun reconstruct(cellsIn: List<Cell>): String {
        val cells = cellsIn.filter { it.text.isNotBlank() }
        if (cells.isEmpty()) return ""
        val anchors = cells.filter { isAnchor(it) }.sortedBy { it.cy }
        if (anchors.size < 2) return groupByY(cells)

        // 行距：相邻锚 cy 差的中位数（同行双物料时差≈0，过滤掉）
        val diffs = anchors.zipWithNext { a, b -> b.cy - a.cy }.filter { it > 4 }
        val pitch = if (diffs.isEmpty()) anchors.first().h * 2.0 else median(diffs)
        val maxDist = pitch * 0.6

        fun assign(slope: Double): Map<Cell, Cell?> = cells.associateWith { cell ->
            if (cell in anchors) cell
            else anchors.minByOrNull { a ->
                kotlin.math.abs(cell.cy - slope * (cell.cx - a.cx) - a.cy)
            }?.takeIf { a ->
                kotlin.math.abs(cell.cy - slope * (cell.cx - a.cx) - a.cy) <= maxDist
            }
        }

        // 列内按序对位：同一列（cx 相近）的格子个数与锚行数相等时，
        // 第 n 个格子必属第 n 行（列内顺序不因倾斜改变），直接对位；
        // 同时用这些对位估倾斜斜率，给个数对不上的格子做修正分配。
        // 只靠最近锚在倾斜位移≈行距时会把右列整列吸进下一行（串行根源）。
        val columns = mutableListOf<MutableList<Cell>>()
        for (cell in cells.sortedBy { it.cx }) {
            val col = columns.lastOrNull()
            if (col != null && cell.cx - col.last().cx <= 60) col += cell
            else columns += mutableListOf(cell)
        }
        val paired = mutableMapOf<Cell, Cell>()
        val slopes = mutableListOf<Double>()
        for (col in columns) {
            if (col.size != anchors.size || col.any { it in anchors }) continue
            for ((cell, anchor) in col.sortedBy { it.cy }.zip(anchors)) {
                paired[cell] = anchor
                val dx = cell.cx - anchor.cx
                if (kotlin.math.abs(dx) >= 150) {
                    ((cell.cy - anchor.cy) / dx)
                        .takeIf { kotlin.math.abs(it) <= 0.15 }?.let { slopes += it }
                }
            }
        }
        val slope = median(slopes).coerceIn(-0.1, 0.1)
        val assigned = assign(slope) + paired

        data class Row(val cy: Double, val cells: MutableList<Cell>)
        val rows = anchors.map { Row(it.cy, mutableListOf()) }
        val rowOf = anchors.zip(rows).toMap()
        val loose = mutableListOf<Cell>()
        for (cell in cells) {
            val a = assigned[cell]
            if (a != null) rowOf[a]?.cells?.add(cell) else loose += cell
        }
        // 非锚格子按 y 分行（固定参照，不漂移），与锚行按 y 合并输出
        val looseRows = groupCellsByY(loose).map { Row(it.first().cy, it.toMutableList()) }
        return (rows + looseRows).sortedBy { it.cy }.joinToString("\n") { row ->
            row.cells.sortedBy { it.left }.joinToString(" ") { it.text.trim() }
        }
    }

    private fun groupCellsByY(cells: List<Cell>): List<List<Cell>> {
        val rows = mutableListOf<MutableList<Cell>>()
        for (cell in cells.sortedBy { it.cy }) {
            val row = rows.lastOrNull()
            // 参照行首格子 cy，不用平均值（平均会随加入格子漂移吸进下一行）
            if (row != null && kotlin.math.abs(cell.cy - row.first().cy) <= cell.h * 0.6) {
                row += cell
            } else {
                rows += mutableListOf(cell)
            }
        }
        return rows
    }

    private fun groupByY(cells: List<Cell>): String =
        groupCellsByY(cells).joinToString("\n") { row ->
            row.sortedBy { it.left }.joinToString(" ") { it.text.trim() }
        }
}
