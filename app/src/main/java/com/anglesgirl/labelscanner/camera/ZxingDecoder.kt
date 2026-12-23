package com.anglesgirl.labelscanner.camera

import android.graphics.Bitmap
import android.util.Log
import zxingcpp.BarcodeReader

/**
 * ZXing-C++ 解码器：C++ 内核（io.github.zxing-cpp:android），替代 Java ZXing。
 *
 * 为什么换（2026-08-11 实测）：
 * - Java ZXing 密集小码（3x 放大后）只能解 13/15、7/10；zxing-cpp 同条件 10/10、15/15 全解
 * - Java ZXing 多码靠 GenericMultipleBarcodeReader 组合爆炸 + 手动涂抹循环易卡死；
 *   zxing-cpp 内核原生多码检测（一次 read 返回全部符号），maxNumberOfSymbols 硬限制 → 天然不卡死
 *
 * 流程：Bitmap → 放大 3x（密集小码实测必需）→ BarcodeReader.read → 全部码文本（去重）。
 */
object ZxingDecoder {

    private const val TAG = "ZxingDecoder"
    /** 实测放大倍数（3x 时 905x1280 测试图 100% 全解） */
    private const val SCALE = 3f
    /** 放大后最长边上限（防大图 3x 后 OOM：4096 原图 3x=12K 会爆，压到 6144 内） */
    private const val MAX_DIM = 6144
    /** 单张最多解出的码数（标签一般 ≤30 码；限 100 防极端图耗时失控） */
    private const val MAX_SYMBOLS = 100

    /**
     * 格式白名单（2026-09-14 首版，2026-09-28 扩增）：
     *
     * 为什么限制：全格式盲扫时，zxing-cpp 会把噪声/图案/反光误判成"几乎不可能
     * 出现的格式"（AZTEC/MAXICODE/RMQR/CODABAR…），产生乱码值。用户实测感受
     * 就是"扫出来一串用不上的垃圾"。
     *
     * 2026-09-28 扩增 EAN_8 / CODE_93 / UPC_E：用户实测"部分条码 App 扫不出、
     * 微信能扫"。白名单首版把这三个也砍了，但 EAN-8（小标签商品码）在耗材
     * 小标签上很常见，CODE_93/UPC_E 偶见于部分品牌标签 —— 三者都有强校验位，
     * 误判率远低于 AZTEC 那类，属于"该留没留"。仍保留砍掉 AZTEC/MAXICODE/
     * RMQR/CODABAR/DATA_BAR/DX_FILM_EDGE（无校验或噪声极易误判）。
     */
    private val FORMATS: Set<BarcodeReader.Format> = setOf(
        BarcodeReader.Format.EAN_13,
        BarcodeReader.Format.UPC_A,
        BarcodeReader.Format.EAN_8,
        BarcodeReader.Format.UPC_E,
        BarcodeReader.Format.CODE_128,
        BarcodeReader.Format.CODE_39,
        BarcodeReader.Format.CODE_93,
        BarcodeReader.Format.ITF,
        BarcodeReader.Format.QR_CODE,
        BarcodeReader.Format.DATA_MATRIX,
        BarcodeReader.Format.PDF_417,
    )

    /**
     * 带位置的解码：返回 (码值, 外接矩形)。
     *
     * 为什么要位置：实测把标签图缩到 35% 后集成码（PDF417）直接解不出，但把它
     * **裁到码区再放大 3x** 就能解出 —— 瓶颈是"码在画面里占多少像素"，不是码本身
     * 难解。拿到位置才能做"裁切放大重试"。
     *
     * 1x 解不出时走 [decodeWithPositionsProgressive] 逐级放大，小码/离得远的码
     * 也能框出来（2026-09-28 用户反馈"部分条码扫不出、微信能扫"）。
     */
    fun decodeWithPositions(original: Bitmap): List<Pair<String, android.graphics.Rect>> {
        val direct = decodeWithPositionsOnce(original, 1f)
        if (direct.isNotEmpty()) return direct
        // 暗光兜底（同 decode）：提亮高对比 → 灰度高对比
        val enhanced = decodeWithPositionsOnce(ImageEnhance.enhanceBright(original), 1f)
        if (enhanced.isNotEmpty()) return enhanced
        return decodeWithPositionsOnce(ImageEnhance.binarize(original), 1f)
    }

    /**
     * 带位置的**渐进**解码：1x → 2x → 3x 逐级，任一尺度解出即返回。
     *
     * 与 [decodeProgressive] 同思路（常见场景快、困难场景兜底），但保留每个码的
     * 位置框 —— 放大后解出的矩形坐标按 scale 除回原图坐标，供定格点选画框。
     * 1x 命中毫秒级；小码/远码 2x/3x 兜底。
     */
    fun decodeWithPositionsProgressive(original: Bitmap): List<Pair<String, android.graphics.Rect>> {
        if (original.width < 10 || original.height < 10) return emptyList()
        for (scale in listOf(1f, 2f, 3f)) {
            val r = decodeWithPositionsOnce(original, scale)
            if (r.isNotEmpty()) return r
        }
        // 暗光兜底：增强后 1x→2x 即可（不再上 3x 增强，避免最坏 9 次解码卡死）
        val enhanced = ImageEnhance.enhanceBright(original)
        for (scale in listOf(1f, 2f)) {
            val r = decodeWithPositionsOnce(enhanced, scale)
            if (r.isNotEmpty()) return r
        }
        val binary = ImageEnhance.binarize(original)
        for (scale in listOf(1f, 2f)) {
            val r = decodeWithPositionsOnce(binary, scale)
            if (r.isNotEmpty()) return r
        }
        return emptyList()
    }

    /**
     * 多码并集解码（只返回值）：1x → 2x → 3x **全跑**，结果按码值去重合并。
     *
     * 为什么不用 [decodeProgressive]（2026-10-01 用户反馈"10 个码只出 6-7 个"）：
     * progressive 是"任一尺度解出即返回"——1x 解出 6 个就直接返回，2x/3x 永远没机会跑；
     * 偏小的码在 1x 下像素不够，直接被截断。并集模式为多码场景设计：三个尺度全跑取并集，
     * 小码在 2x/3x 被解出后并入结果。**单码场景继续用 progressive（快），多码场景用本函数。**
     *
     * 增强兜底：三个 plain 尺度全空才走增强（暗光场景），好光下不浪费时间。
     * 注意 AGENTS.md 物理限制：高密度 DM 码每模块 <3px 时实时帧无论如何解不出，
     * 那种走全分辨率拍照裁切，本函数不解决物理问题，只解决"截断"问题。
     */
    fun decodeUnion(original: Bitmap): List<String> {
        if (original.width < 10 || original.height < 10) return emptyList()
        val acc = linkedSetOf<String>()
        for (scale in listOf(1f, 2f, 3f)) {
            acc.addAll(decodeOnce(original, scale))
        }
        if (acc.isEmpty()) {
            val enhanced = ImageEnhance.enhanceBright(original)
            for (scale in listOf(1f, 2f)) acc.addAll(decodeOnce(enhanced, scale))
        }
        if (acc.isEmpty()) {
            val binary = ImageEnhance.binarize(original)
            for (scale in listOf(1f, 2f)) acc.addAll(decodeOnce(binary, scale))
        }
        return acc.toList()
    }

    /**
     * 多码并集解码（渐进早停版）：与 [decodeUnion] 同样的 7 遍顺序（原图 1x/2x/3x →
     * 增强 1x/2x → 二值 1x/2x），但每遍后检查 [stopWhen]——一旦累计码集满足
     * 条件就立即返回，不再跑后面的尺度。
     *
     * 铁律（2026-11-02 CTL-2300HK 教训）：只有调用方确认“码已够数”时才能早停；
     * 条件不满足时一遍都不能少，本函数退化成与 decodeUnion 完全相同的结果，
     * 绝不返回不完整的码集。调用方用标签 QTY 作够数标准（见 StaticRecognizer）。
     * 空累计集永不触发早停（QTY > 0 时 0 个码不可能够数）。
     */
    fun decodeUnionUntil(original: Bitmap, stopWhen: (List<String>) -> Boolean): List<String> {
        if (original.width < 10 || original.height < 10) return emptyList()
        val acc = linkedSetOf<String>()
        for (scale in listOf(1f, 2f, 3f)) {
            acc.addAll(decodeOnce(original, scale))
            if (acc.isNotEmpty() && stopWhen(acc.toList())) {
                Log.i(TAG, "[UNION_EARLY_STOP] stop after plain ${scale}x, codes=${acc.size}")
                return acc.toList()
            }
        }
        if (acc.isEmpty()) {
            val enhanced = ImageEnhance.enhanceBright(original)
            for (scale in listOf(1f, 2f)) {
                acc.addAll(decodeOnce(enhanced, scale))
                if (acc.isNotEmpty() && stopWhen(acc.toList())) {
                    Log.i(TAG, "[UNION_EARLY_STOP] stop after enhanced ${scale}x, codes=${acc.size}")
                    return acc.toList()
                }
            }
        }
        if (acc.isEmpty()) {
            val binary = ImageEnhance.binarize(original)
            for (scale in listOf(1f, 2f)) {
                acc.addAll(decodeOnce(binary, scale))
                if (acc.isNotEmpty() && stopWhen(acc.toList())) {
                    Log.i(TAG, "[UNION_EARLY_STOP] stop after binary ${scale}x, codes=${acc.size}")
                    return acc.toList()
                }
            }
        }
        return acc.toList()
    }

    /**
     * 多码并集解码（值 + 位置框）：点选定格用。
     *
     * 同 [decodeUnion] 的思路，但保留每个码的位置框 —— 同一码值在多个尺度解出时
     * 保留首次出现的框（坐标已按 scale 还原到原图，可比）。定格点选要求"框位与
     * 画面严格对应"，所以定格那一刻用本函数重解当前帧，而不是复用直播流里的
     * progressive 结果（后者可能在 1x 就提前返回，丢了小码）。
     */
    fun decodeWithPositionsUnion(original: Bitmap): List<Pair<String, android.graphics.Rect>> {
        if (original.width < 10 || original.height < 10) return emptyList()
        val acc = linkedMapOf<String, android.graphics.Rect>()
        for (scale in listOf(1f, 2f, 3f)) {
            for ((v, r) in decodeWithPositionsOnce(original, scale)) acc.putIfAbsent(v, r)
        }
        if (acc.isEmpty()) {
            val enhanced = ImageEnhance.enhanceBright(original)
            for (scale in listOf(1f, 2f)) {
                for ((v, r) in decodeWithPositionsOnce(enhanced, scale)) acc.putIfAbsent(v, r)
            }
        }
        if (acc.isEmpty()) {
            val binary = ImageEnhance.binarize(original)
            for (scale in listOf(1f, 2f)) {
                for ((v, r) in decodeWithPositionsOnce(binary, scale)) acc.putIfAbsent(v, r)
            }
        }
        return acc.map { (v, r) -> v to r }
    }

    private fun decodeWithPositionsOnce(original: Bitmap, scale: Float): List<Pair<String, android.graphics.Rect>> {
        if (original.width < 10 || original.height < 10) return emptyList()
        return try {
            var w = original.width
            var h = original.height
            var scaled = original
            if (scale > 1f) {
                w = (original.width * scale).toInt()
                h = (original.height * scale).toInt()
                val maxDim = maxOf(w, h)
                if (maxDim > MAX_DIM) {
                    val ratio = MAX_DIM.toFloat() / maxDim
                    w = (w * ratio).toInt().coerceAtLeast(1)
                    h = (h * ratio).toInt().coerceAtLeast(1)
                }
                scaled = Bitmap.createScaledBitmap(original, w, h, true)
            }
            val reader = BarcodeReader(
                BarcodeReader.Options(
                    formats = FORMATS,
                    tryHarder = true,
                    tryRotate = true,
                    tryInvert = true,
                    tryDownscale = true,
                    maxNumberOfSymbols = MAX_SYMBOLS,
                )
            )
            val results = reader.read(scaled)
            if (scaled !== original) scaled.recycle()

            results.mapNotNull { b ->
                val text = b.text?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val rect = runCatching {
                    val p = b.position
                    val xs = listOf(p.topLeft.x, p.topRight.x, p.bottomLeft.x, p.bottomRight.x)
                    val ys = listOf(p.topLeft.y, p.topRight.y, p.bottomLeft.y, p.bottomRight.y)
                    android.graphics.Rect(
                        (xs.min() / scale).toInt(), (ys.min() / scale).toInt(),
                        (xs.max() / scale).toInt(), (ys.max() / scale).toInt(),
                    )
                }.getOrNull() ?: return@mapNotNull null
                text to rect
            }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "decodeWithPositions OOM (input ${original.width}x${original.height}, scale $scale): ${e.message}")
            emptyList()
        } catch (e: Throwable) {
            Log.w(TAG, "decodeWithPositions failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * 解码一张 Bitmap（**带暗光增强兜底**：原图 → 提亮高对比 → 灰度高对比）。
     *
     * 为什么需要增强兜底（2026-09-17 用户反馈"光线稍暗识别能力骤降"）：
     * 暗光下对比度低、条码模块边界糊，原图直接解不出。先按原图快速解一次，
     * 失败再增强重试 —— 亮光下只跑一次（零开销），暗光下多跑两次 GPU 增强解
     * （毫秒级增强 + 解码），把"暗光扫不出"救回来。
     *
     * ⚠️ **scale 要按场景选，不是越大越好**：
     * - **静态图 / 密集小码** → 用 3x（`SCALE`）。实测 905×1280 的标签图上条码只有
     *   17~27px 高、模块宽约 1px，不放大解不出；放大后 10/10、15/15 全解。
     * - **实时预览里的单码字段**（托盘号 / 物料 / 日期 / 型号）→ **用 1x**。
     *   分析帧本身已是 1920×1080，一维条码在这里像素充足，再放大 3x 到 5760×3240
     *   （1860 万像素、ARGB 约 74MB）会让单次解码涨到 1~3 秒 —— 用户表现为
     *   **「能识别但很慢，要举很久」**（2026-09 实测反馈：托盘码）。
     *   而且托盘标签常包着塑料膜，**反光区会被一起放大**，反而更难解。
     *
     * @param scale 放大倍数，1f = 原始分辨率（快），3f = 强通道（慢但能啃小码）
     */
    fun decode(original: Bitmap, scale: Float = SCALE): List<String> {
        val direct = decodeOnce(original, scale)
        if (direct.isNotEmpty()) return direct
        // 暗光兜底：提亮+高对比
        val enhanced = decodeOnce(ImageEnhance.enhanceBright(original), scale)
        if (enhanced.isNotEmpty()) return enhanced
        // 再兜底：灰度高对比（近似二值化）
        return decodeOnce(ImageEnhance.binarize(original), scale)
    }

    /**
     * 缩小整帧解码（2026-12-23 CPJ3000 整箱真机：8 个短 SN 右侧密集排列，
     * 条码高小、行距紧。离线用真机截图模拟 4K 帧验证：整帧原尺寸解 7/8，
     * 整帧缩到 1920 宽解出缺的那个、并集 8/8 全齐且只要约 0.5 秒；原分块
     * 11 块全跑要约 11 秒（桌面模拟，手机更慢）且全跑完才上报——帧周期被
     * 拖到秒级，busy 期间新帧全丢，漏的 2 个迟迟等不到一张被处理的清晰帧。
     * 缩小改变检测尺度，矮条码反而更容易被定位，tryDownscale 内部多尺度
     * 替代不了这一步（实测并集才全）。targetWidth >= 原宽时等同 1x。 */
    fun decodeDownscaled(original: Bitmap, targetWidth: Int): List<String> {
        if (original.width <= targetWidth) return decodeOnce(original, 1f)
        return decodeOnce(original, targetWidth.toFloat() / original.width)
    }

    /**
     * 柔化整帧解码（2026-12-23 CPJ3000 真机半分钟只出 2-3/8，vc65 缩图
     * 阶段仍救不回）：这类标签印刷涨墨——黑条偏粗、窄白缝只剩 2-3px，
     * 条宽比失真，zxing-cpp 原图/缩图/分块都只解 1-4/8（4 张真机图
     * 1536~2046 宽离线实测一致）。高斯模糊（核≈宽/300）或中值3+高阈值
     * 二值化能把条宽比拉回正常，8/8 全解；安卓无现成高斯/中值，用
     * 「缩一半再放大回」往返两次等效柔化（先归一到 1920 宽保证柔化
     * 强度与帧尺寸无关），离线同管线 4 图原生全 8/8、模拟 4K 帧 7-8/8，
     * 箱号/UPC 一并解出。只作整箱并集的一个阶段，解不出不影响其它阶段。
     */
    fun decodeSoftened(original: Bitmap): List<String> {
        if (original.width < 40 || original.height < 40) return emptyList()
        var cur = original
        var owned: Bitmap? = null
        try {
            if (cur.width > 1920) {
                val h = (cur.height.toFloat() * 1920 / cur.width).toInt().coerceAtLeast(1)
                owned = Bitmap.createScaledBitmap(cur, 1920, h, true)
                cur = owned
            }
            repeat(2) {
                val half = Bitmap.createScaledBitmap(
                    cur, (cur.width / 2).coerceAtLeast(1), (cur.height / 2).coerceAtLeast(1), true,
                )
                val back = Bitmap.createScaledBitmap(half, cur.width, cur.height, true)
                half.recycle()
                owned?.recycle()
                owned = back
                cur = back
            }
            return decodeOnce(cur, 1f)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "decodeSoftened OOM (input ${original.width}x${original.height}): ${e.message}")
            return emptyList()
        } catch (e: Throwable) {
            Log.w(TAG, "decodeSoftened failed: ${e.message}")
            return emptyList()
        } finally {
            owned?.recycle()
        }
    }

    /** 单次解码（无增强），scale 同上；scale < 1 为缩小。maxDim 限缩放后最长边。 */
    private fun decodeOnce(original: Bitmap, scale: Float, maxDim: Int = MAX_DIM): List<String> {
        if (original.width < 10 || original.height < 10) return emptyList()
        return try {
            var w = original.width
            var h = original.height
            var scaled = original
            if (scale != 1f) {
                w = (original.width * scale).toInt().coerceAtLeast(1)
                h = (original.height * scale).toInt().coerceAtLeast(1)
                // 大图保护：缩放后最长边超过上限则等比收(防 3x 大图 OOM)
                val longest = maxOf(w, h)
                if (longest > maxDim) {
                    val ratio = maxDim.toFloat() / longest
                    w = (w * ratio).toInt().coerceAtLeast(1)
                    h = (h * ratio).toInt().coerceAtLeast(1)
                }
                scaled = Bitmap.createScaledBitmap(original, w, h, true)
            }

            val reader = BarcodeReader(
                BarcodeReader.Options(
                    formats = FORMATS,
                    tryHarder = true,            // 密集小码实测必需
                    tryRotate = true,            // 防拍歪
                    tryInvert = true,            // 反色条码
                    tryDownscale = true,         // 自动降采样多尺度（实测对多码全解关键）
                    maxNumberOfSymbols = MAX_SYMBOLS,
                )
            )
            val results = reader.read(scaled)
            if (scaled !== original) scaled.recycle()

            results
                .mapNotNull { it.text?.trim()?.takeIf { t -> t.isNotEmpty() } }
                .distinct()
                .also { Log.d(TAG, "zxing-cpp decoded ${it.size} barcodes (${w}x${h})") }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "zxing-cpp OOM (input ${original.width}x${original.height}): ${e.message}")
            emptyList()
        } catch (e: Throwable) {
            Log.w(TAG, "zxing-cpp decode failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * 渐进解码：**1x → 2x → 3x 逐级尝试，任一尺度解出即返回**。
     *
     * 为什么（2026-09-14 用户反馈"拆码扫码扫很久"）：
     * 实时扫码的分析帧已是 1920×1080 —— 用户对准后，码在画面里通常占足够像素，
     * **1x 就能解出（几十毫秒）**；只有码很小 / 离得远时才需要放大。
     * 原来集成码模式一刀切直接 3x，把 5760×3240 的图喂给解码器，单次 1~3 秒，
     * 用户体感就是"举着扫很久"。渐进解码让**常见场景快、困难场景兜底**：
     * 1x 命中 → 毫秒级；1x 解不出再 2x（约 0.2~0.5 秒），仍不行才上 3x 强通道。
     *
     * 最坏情况（三档全失败）比直接 3x 多两次快尝试，代价很小；而常见情况快一个数量级。
     */
    fun decodeProgressive(original: Bitmap): List<String> {
        if (original.width < 10 || original.height < 10) return emptyList()
        for (scale in listOf(1f, 2f, 3f)) {
            val r = decodeOnce(original, scale)
            if (r.isNotEmpty()) return r
        }
        // 暗光兜底：增强后 1x→2x 即可（不再上 3x 增强，避免最坏 9 次解码卡死）
        val enhanced = ImageEnhance.enhanceBright(original)
        for (scale in listOf(1f, 2f)) {
            val r = decodeOnce(enhanced, scale)
            if (r.isNotEmpty()) return r
        }
        val binary = ImageEnhance.binarize(original)
        for (scale in listOf(1f, 2f)) {
            val r = decodeOnce(binary, scale)
            if (r.isNotEmpty()) return r
        }
        return emptyList()
    }

    /**
     * 分块裁剪解码（2026-12-19 TL-410X 整箱标签两轮实测）：右侧一列密集长
     * Code128，条纹细、静区被印字侵占。离线用真机图（1536px）验证：
     * 整图 0 码；标签在帧内宽 1440 时半幅 2x 能解，宽 1080 时整帧/半幅
     * 全灭、**四分之一小块 3x 能解 6 条**（块越小、放大后条纹像素越够，
     * 且邻近码的干扰越少）；箱号 CA 码反而只在 1x 解出、放大即丢。
     * 故分块 = 四分块（带重叠）3x + 半幅/中心 2x + 半幅 1x，全部取并集。
     */
    private fun tileSpecs(w: Int, h: Int): List<Pair<IntArray, Float>> = listOf(
        // 四分块 3x（密集长码主力）
        intArrayOf(0, 0, w * 5 / 8, h * 5 / 8) to 3f,
        intArrayOf(w * 3 / 8, 0, w, h * 5 / 8) to 3f,
        intArrayOf(0, h * 3 / 8, w * 5 / 8, h) to 3f,
        intArrayOf(w * 3 / 8, h * 3 / 8, w, h) to 3f,
        // 半幅/中心 2x
        intArrayOf(w / 2, 0, w, h) to 2f, intArrayOf(0, 0, w / 2, h) to 2f,
        intArrayOf(0, 0, w, h / 2) to 2f, intArrayOf(0, h / 2, w, h) to 2f,
        intArrayOf(w / 5, h / 5, w * 4 / 5, h * 4 / 5) to 2f,
        // 半幅 1x（箱号类放大即丢的码）
        intArrayOf(w / 2, 0, w, h) to 1f, intArrayOf(0, h / 2, w, h) to 1f,
    )

    fun decodeTiled(original: Bitmap): List<String> {
        if (original.width < 40 || original.height < 40) return emptyList()
        val acc = linkedSetOf<String>()
        for ((rect, scale) in tileSpecs(original.width, original.height)) {
            val (x, y, x2, y2) = rect
            val tile = Bitmap.createBitmap(original, x, y, x2 - x, y2 - y)
            acc.addAll(decodeOnce(tile, scale))
            tile.recycle()
        }
        return acc.toList()
    }

    /** 分块总数（整箱轮转分块用，见 decodeTiledStaged）。 */
    val tileCount: Int get() = tileSpecs(8, 8).size

    /**
     * 整箱分块补漏（2026-12-23 CPJ3000 慢扫教训）：分块只作补漏、不再每帧
     * 11 块全跑。① 每块缩放后最长边限 2560（原 6144：4K 帧四分块原生已
     * 2400 宽，放大到 6144 纯插值无新信息，单块桌面模拟 1.5~2 秒）；
     * ② 每帧只跑 [tileBudget] 块、从 [startTile] 轮转，3 帧覆盖全部 11 块，
     * 帧周期降下来才有更多清晰帧被处理；③ 每块解完立即回调上报、够数
     * （[stopWhen]）立即停，不等整轮跑完。整帧全灭时调用方传 budget=全部，
     * 保持旧行为（TL-410X 整帧解不出只能靠分块）。
     * 返回下一帧的起始块序号。
     */
    fun decodeTiledStaged(
        original: Bitmap,
        startTile: Int,
        tileBudget: Int,
        onCodes: (List<String>) -> Unit,
        stopWhen: () -> Boolean,
    ): Int {
        if (original.width < 40 || original.height < 40) return startTile
        val specs = tileSpecs(original.width, original.height)
        var idx = ((startTile % specs.size) + specs.size) % specs.size
        var ran = 0
        while (ran < tileBudget && !stopWhen()) {
            val (rect, scale) = specs[idx]
            val (x, y, x2, y2) = rect
            val tile = Bitmap.createBitmap(original, x, y, x2 - x, y2 - y)
            val codes = decodeOnce(tile, scale, maxDim = 2560)
            tile.recycle()
            if (codes.isNotEmpty()) onCodes(codes)
            idx = (idx + 1) % specs.size
            ran++
        }
        return idx
    }

    /** 分块解码带位置（pickMode 定格点选兜底）：矩形坐标还原到原图。 */
    fun decodeTiledWithPositions(original: Bitmap): List<Pair<String, android.graphics.Rect>> {
        if (original.width < 40 || original.height < 40) return emptyList()
        val acc = linkedMapOf<String, android.graphics.Rect>()
        for ((rect, scale) in tileSpecs(original.width, original.height)) {
            val (x, y, x2, y2) = rect
            val tile = Bitmap.createBitmap(original, x, y, x2 - x, y2 - y)
            for ((v, r) in decodeWithPositionsOnce(tile, scale)) {
                acc.putIfAbsent(v, android.graphics.Rect(r.left + x, r.top + y, r.right + x, r.bottom + y))
            }
            tile.recycle()
        }
        return acc.map { (v, r) -> v to r }
    }
}
