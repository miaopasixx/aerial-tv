package app.orchard.tv.player

import android.graphics.Bitmap
import android.graphics.Color
import java.nio.charset.StandardCharsets

/**
 * 纯 Kotlin 标准 QR 二维码生成（ISO/IEC 18004，Version 1..6，ECC-L，Byte 模式）。
 *
 * 用途：把手机输入页局域网地址（约 35~50 字节）直接画成屏幕二维码，零第三方依赖。
 */
object QrCode {

    private data class Spec(
        val version: Int,
        val dataBytes: Int,
        val ecPerBlock: Int,
        val blocks: Int,
        val align: Int?,
    )

    private val SPECS = arrayOf(
        Spec(1, 19, 7, 1, null),
        Spec(2, 34, 10, 1, 18),
        Spec(3, 55, 15, 1, 22),
        Spec(4, 80, 20, 1, 26),
        Spec(5, 108, 26, 1, 30),
        Spec(6, 136, 18, 2, 34),
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    /** 把字符串编码成黑白二维码矩阵（true=黑，false=白），超出容量返回 null。 */
    fun encodeMatrix(text: String): Array<BooleanArray>? {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        // Byte 模式头部：4 bit mode (0100) + 8 bit length = 12 bit，末尾补 4 bit terminator
        val spec = SPECS.firstOrNull { 2 + payload.size <= it.dataBytes } ?: return null

        val bits = ArrayList<Int>(spec.dataBytes * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits += (value ushr i) and 1
        }

        pushBits(0b0100, 4)
        pushBits(payload.size, 8)
        for (b in payload) pushBits(b.toInt() and 0xff, 8)

        val capBits = spec.dataBytes * 8
        val term = minOf(4, capBits - bits.size)
        repeat(term) { bits += 0 }
        while (bits.size % 8 != 0) bits += 0

        val data = ByteArray(spec.dataBytes)
        var byteAt = 0
        var i = 0
        while (i < bits.size) {
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i + b]
            data[byteAt++] = v.toByte()
            i += 8
        }
        val pad = byteArrayOf(0xec.toByte(), 0x11.toByte())
        var padIdx = 0
        while (byteAt < spec.dataBytes) {
            data[byteAt++] = pad[padIdx and 1]
            padIdx++
        }

        val blockDataSize = spec.dataBytes / spec.blocks
        val dataBlocks = Array(spec.blocks) { b ->
            data.copyOfRange(b * blockDataSize, (b + 1) * blockDataSize)
        }
        val ecBlocks = Array(spec.blocks) { b ->
            reedSolomon(dataBlocks[b], spec.ecPerBlock)
        }

        val stream = ByteArray(spec.dataBytes + spec.blocks * spec.ecPerBlock)
        var s = 0
        for (idx in 0 until blockDataSize) {
            for (b in 0 until spec.blocks) stream[s++] = dataBlocks[b][idx]
        }
        for (idx in 0 until spec.ecPerBlock) {
            for (b in 0 until spec.blocks) stream[s++] = ecBlocks[b][idx]
        }

        val size = 17 + 4 * spec.version
        val mod = Array(size) { BooleanArray(size) }
        val fn = Array(size) { BooleanArray(size) }

        placeFinder(mod, fn, 0, 0)
        placeFinder(mod, fn, 0, size - 7)
        placeFinder(mod, fn, size - 7, 0)

        // 分隔线 + 时序线
        for (p in 0 until size) {
            if (!fn[6][p]) {
                fn[6][p] = true
                mod[6][p] = (p % 2 == 0)
            }
            if (!fn[p][6]) {
                fn[p][6] = true
                mod[p][6] = (p % 2 == 0)
            }
        }

        spec.align?.let { c -> placeAlignment(mod, fn, c, c) }

        // 暗模块与格式保留区
        val darkRow = 4 * spec.version + 9
        fn[darkRow][8] = true
        mod[darkRow][8] = true
        markFormatReserved(fn, size)

        // 按之字形从右下角填数据位
        var bitIdx = 0
        val totalBits = stream.size * 8
        var col = size - 1
        var up = true
        while (col > 0) {
            if (col == 6) col--
            var r = if (up) size - 1 else 0
            while (r in 0 until size) {
                for (dc in 0..1) {
                    val c = col - dc
                    if (!fn[r][c]) {
                        val bit = if (bitIdx < totalBits) {
                            ((stream[bitIdx ushr 3].toInt() and 0xff) ushr (7 - (bitIdx and 7))) and 1 == 1
                        } else {
                            false
                        }
                        mod[r][c] = bit
                        bitIdx++
                    }
                }
                r += if (up) -1 else 1
            }
            col -= 2
            up = !up
        }

        var bestMask = 0
        var bestScore = Int.MAX_VALUE
        var bestGrid: Array<BooleanArray>? = null
        for (mask in 0 until 8) {
            val cand = Array(size) { r -> mod[r].clone() }
            for (r in 0 until size) {
                for (c in 0 until size) {
                    if (!fn[r][c] && maskBit(mask, r, c)) cand[r][c] = !cand[r][c]
                }
            }
            writeFormat(cand, size, mask)
            val score = penalty(cand, size)
            if (score < bestScore) {
                bestScore = score
                bestMask = mask
                bestGrid = cand
            }
        }
        return bestGrid
    }

    /** 渲染成带 2 格白边的清晰位图（最近邻缩放）。 */
    fun renderBitmap(text: String, pixelSize: Int): Bitmap? {
        val matrix = encodeMatrix(text) ?: return null
        val n = matrix.size
        val quiet = 2
        val total = n + quiet * 2
        val cell = (pixelSize / total).coerceAtLeast(2)
        val outSize = total * cell
        val pixels = IntArray(outSize * outSize) { Color.WHITE }
        for (r in 0 until n) {
            for (c in 0 until n) {
                if (!matrix[r][c]) continue
                val y0 = (r + quiet) * cell
                val x0 = (c + quiet) * cell
                for (dy in 0 until cell) {
                    val rowOff = (y0 + dy) * outSize + x0
                    for (dx in 0 until cell) {
                        pixels[rowOff + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, outSize, outSize, Bitmap.Config.ARGB_8888)
    }

    private fun placeFinder(mod: Array<BooleanArray>, fn: Array<BooleanArray>, top: Int, left: Int) {
        val size = mod.size
        for (dr in -1..7) {
            for (dc in -1..7) {
                val r = top + dr
                val c = left + dc
                if (r !in 0 until size || c !in 0 until size) continue
                fn[r][c] = true
                mod[r][c] = if (dr in 0..6 && dc in 0..6) {
                    dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr in 2..4 && dc in 2..4)
                } else {
                    false
                }
            }
        }
    }

    private fun placeAlignment(mod: Array<BooleanArray>, fn: Array<BooleanArray>, cr: Int, cc: Int) {
        for (dr in -2..2) {
            for (dc in -2..2) {
                val r = cr + dr
                val c = cc + dc
                fn[r][c] = true
                mod[r][c] = (kotlin.math.max(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1)
            }
        }
    }

    private fun markFormatReserved(fn: Array<BooleanArray>, size: Int) {
        for (i in 0..8) {
            if (i != 6) {
                fn[8][i] = true
                fn[i][8] = true
            }
        }
        for (i in 0..7) fn[8][size - 1 - i] = true
        for (i in 0..6) fn[size - 1 - i][8] = true
    }

    private fun writeFormat(mod: Array<BooleanArray>, size: Int, mask: Int) {
        // ECC Level L = 01
        val data = (0b01 shl 3) or mask
        var rem = data shl 10
        for (bit in 14 downTo 10) {
            if (((rem ushr bit) and 1) != 0) rem = rem xor (0x537 shl (bit - 10))
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        fun b(idx: Int): Boolean = ((bits ushr idx) and 1) != 0

        // 左上角横竖条
        val cCoords = intArrayOf(0, 1, 2, 3, 4, 5, 7, 8)
        for (i in 0..7) mod[8][cCoords[i]] = b(14 - i)
        val rCoords = intArrayOf(8, 7, 5, 4, 3, 2, 1, 0)
        for (i in 0..6) mod[rCoords[i + 1]][8] = b(6 - i)
        // 右上角 + 左下角副本
        for (i in 0..7) mod[8][size - 1 - i] = b(i)
        for (i in 0..6) mod[size - 1 - i][8] = b(14 - i)
    }

    private fun maskBit(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> ((r / 2) + (c / 3)) % 2 == 0
        5 -> ((r * c) % 2) + ((r * c) % 3) == 0
        6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
        else -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
    }

    private fun penalty(m: Array<BooleanArray>, n: Int): Int {
        var score = 0
        // 规则 1：同色连续 >= 5
        for (r in 0 until n) {
            var run = 1
            for (c in 1 until n) {
                if (m[r][c] == m[r][c - 1]) {
                    run++
                } else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (c in 0 until n) {
            var run = 1
            for (r in 1 until n) {
                if (m[r][c] == m[r - 1][c]) {
                    run++
                } else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        // 规则 2：2x2 同色块
        for (r in 0 until n - 1) {
            for (c in 0 until n - 1) {
                val v = m[r][c]
                if (v == m[r][c + 1] && v == m[r + 1][c] && v == m[r + 1][c + 1]) score += 3
            }
        }
        // 规则 4：暗模块比例
        var dark = 0
        for (r in 0 until n) for (c in 0 until n) if (m[r][c]) dark++
        val pct = (dark * 100) / (n * n)
        score += (kotlin.math.abs(pct - 50) / 5) * 10
        return score
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun reedSolomon(data: ByteArray, ecCount: Int): ByteArray {
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) {
            val next = IntArray(gen.size + 1)
            val factor = GF_EXP[i]
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor gfMul(gen[j], factor)
            }
            gen = next
        }
        val rem = IntArray(ecCount)
        for (b in data) {
            val lead = (b.toInt() and 0xff) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecCount - 1)
            rem[ecCount - 1] = 0
            if (lead != 0) {
                for (j in 0 until ecCount) {
                    rem[j] = rem[j] xor gfMul(gen[j + 1], lead)
                }
            }
        }
        return ByteArray(ecCount) { rem[it].toByte() }
    }

    /** 把字符串渲染为带白边静区的正方形 Bitmap，失败返回 null。 */
    fun toBitmap(text: String, sizePx: Int): Bitmap? {
        val matrix = encodeMatrix(text) ?: return null
        val n = matrix.size
        val quiet = 2
        val total = n + quiet * 2
        val scale = (sizePx / total).coerceAtLeast(2)
        val dim = total * scale
        val pixels = IntArray(dim * dim) { Color.WHITE }
        for (r in 0 until n) {
            for (c in 0 until n) {
                if (!matrix[r][c]) continue
                val y0 = (r + quiet) * scale
                val x0 = (c + quiet) * scale
                for (dy in 0 until scale) {
                    val rowOffset = (y0 + dy) * dim + x0
                    for (dx in 0 until scale) {
                        pixels[rowOffset + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, dim, dim, Bitmap.Config.ARGB_8888)
    }
}
