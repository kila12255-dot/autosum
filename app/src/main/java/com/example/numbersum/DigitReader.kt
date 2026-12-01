package com.example.numbersum

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 画面の数字を、文字認識を使わずに読み取る。
 * 1. 数字の塗り色（金色〜オレンジ、灰色）の画素だけを取り出す
 * 2. つながった塊ごとに1文字として切り出す
 * 3. 各文字を 20x28 の格子に縮めて、登録済みの文字の形（TEMPLATE_DATA）と比べる
 * 文字の大きさが違っても、縮めて比べるので同じように読める。
 */
object DigitReader {
    private const val GW = 20
    private const val GH = 28
    private const val ACCEPT = 14 // これより形が違う文字は「?」にする
    const val NONE = "数字を読み取れませんでした"

    private class Box(val x: Int, val y: Int, val w: Int, val h: Int, val area: Int)
    private class Tpl(val ch: Char, val grid: ByteArray, val dil: ByteArray)

    private val templates: List<Tpl> by lazy {
        TEMPLATE_DATA.map { s ->
            val hex = s.substring(2)
            val g = ByteArray(GW * GH)
            for (i in g.indices) {
                val nib = Character.digit(hex[i / 4], 16)
                g[i] = ((nib shr (3 - i % 4)) and 1).toByte()
            }
            Tpl(s[0], g, dilate(g))
        }
    }

    /** 切り出した画像から数字を読んで、表示用の文章にして返す */
    class Reading(val text: String, val count: Int, val unknown: Boolean)

    fun read(src: Bitmap): String = readDetailed(src).text

    /** 表示用の文章に加えて、読み取った「数字の個数」も返す */
    fun readDetailed(src: Bitmap): Reading {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val mask = BooleanArray(w * h)
        val hsv = FloatArray(3)
        for (i in px.indices) {
            Color.colorToHSV(px[i], hsv)
            val hue = hsv[0]
            val sat = hsv[1]
            val v = hsv[2]
            // 金色・オレンジの数字
            val gold = hue >= 18f && hue <= 68f && sat > 0.35f && v > 0.55f
            // 灰色（ピンクがかった白〜茶色）の数字
            val gray = (hue <= 25f || hue >= 340f) && sat > 0.06f && sat < 0.5f && v > 0.45f && v < 0.97f
            mask[i] = gold || gray
        }

        val glyphs = findGlyphs(mask, w, h)
        if (glyphs.isEmpty()) return Reading(NONE, 0, false)
        val maxH = glyphs.maxOf { it.h }

        // 行ごとにまとめて、左から右へ並べる
        val rows = ArrayList<MutableList<Box>>()
        for (b in glyphs.sortedBy { it.y + it.h / 2.0 }) {
            val cy = b.y + b.h / 2.0
            val last = rows.lastOrNull()
            if (last == null || abs(cy - last.map { it.y + it.h / 2.0 }.average()) > 0.5 * maxH) {
                rows.add(mutableListOf(b))
            } else {
                last.add(b)
            }
        }

        val sb = StringBuilder()
        var total = 0L
        var count = 0
        var unknown = false
        for (row in rows) {
            val text = row.sortedBy { it.x }.map { b ->
                val (c, d) = classify(normalize(mask, w, b))
                if (d <= ACCEPT) c else '?'
            }.joinToString("")
            var rowSum = 0L
            var bad = false
            val parts = text.split('+').filter { it.isNotEmpty() }
            count += parts.size
            for (part in parts) {
                val n = part.toLongOrNull()
                if (n == null) bad = true else rowSum += n
            }
            total += rowSum
            if (bad) {
                unknown = true
                sb.append(text).append(" = 読めない文字あり\n")
            } else {
                sb.append(text).append(" = ").append("%,d".format(rowSum)).append('\n')
            }
        }
        val head = "合計 %,d".format(total) + if (unknown) "（※?の行は不確か）" else ""
        return Reading(head + "\n" + sb.toString().trimEnd(), count, unknown)
    }

    /** つながった画素の塊を探して、文字の大きさのものだけ残す */
    private fun findGlyphs(mask: BooleanArray, w: Int, h: Int): List<Box> {
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val all = ArrayList<Box>()
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            var area = 0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % w
                val y = p / w
                area++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val q = ny * w + nx
                    if (mask[q] && !seen[q]) {
                        seen[q] = true
                        stack[sp++] = q
                    }
                }
            }
            all.add(Box(minX, minY, maxX - minX + 1, maxY - minY + 1, area))
        }
        if (all.isEmpty()) return all
        val maxH = all.maxOf { it.h }
        return all.filter { it.h >= 0.3 * maxH && it.w >= 0.1 * maxH && it.area >= 0.02 * maxH * maxH }
    }

    /** 1文字ぶんの画素を、20x28 の格子（0か1）に縮める */
    private fun normalize(mask: BooleanArray, w: Int, b: Box): ByteArray {
        val g = ByteArray(GW * GH)
        val sc = min(GW.toDouble() / b.w, GH.toDouble() / b.h)
        val ox = (GW - b.w * sc) / 2
        val oy = (GH - b.h * sc) / 2
        for (gy in 0 until GH) {
            val ys = max(0, floor((gy - oy) / sc).toInt())
            val ye = min(b.h, ceil((gy + 1 - oy) / sc).toInt())
            if (ye <= ys) continue
            for (gx in 0 until GW) {
                val xs = max(0, floor((gx - ox) / sc).toInt())
                val xe = min(b.w, ceil((gx + 1 - ox) / sc).toInt())
                if (xe <= xs) continue
                var cnt = 0
                for (yy in ys until ye) for (xx in xs until xe) {
                    if (mask[(b.y + yy) * w + b.x + xx]) cnt++
                }
                if (cnt.toDouble() / ((ye - ys) * (xe - xs)) >= 0.5) g[gy * GW + gx] = 1
            }
        }
        return g
    }

    private fun dilate(g: ByteArray): ByteArray {
        val o = ByteArray(g.size)
        for (y in 0 until GH) for (x in 0 until GW) {
            var v = 0
            for (dy in -1..1) for (dx in -1..1) {
                val yy = y + dy
                val xx = x + dx
                if (yy in 0 until GH && xx in 0 until GW && g[yy * GW + xx].toInt() == 1) v = 1
            }
            o[y * GW + x] = v.toByte()
        }
        return o
    }

    /** いちばん形が近い登録文字と、その違いの大きさを返す（1マスのずれは許す） */
    private fun classify(g: ByteArray): Pair<Char, Int> {
        val dg = dilate(g)
        var bestD = Int.MAX_VALUE
        var bestC = '?'
        for (t in templates) {
            var d = 0
            for (i in g.indices) {
                if (g[i].toInt() == 1 && t.dil[i].toInt() == 0) d++
                if (t.grid[i].toInt() == 1 && dg[i].toInt() == 0) d++
            }
            if (d < bestD) {
                bestD = d
                bestC = t.ch
            }
        }
        return Pair(bestC, bestD)
    }

    // 登録済みの文字の形（文字:20x28の格子を16進数にしたもの）。金色・灰色など、見た目の違う数字から集めた見本。
    private val TEMPLATE_DATA = listOf(
        "6:03fc007fe00fff80fff80fff00ffe00ffe00f0000e0000e0000e0000e0000fc000ffe00fff00fff00f0700e0700e0700e0700e0780f0f80fff00fff00fff00fff00fff007fe0",
        "4:000e0001e0001f0003e0007e0007e000fe000fe001fe003ce0038e0078e00f0e01e0e01e0e01e1f01fff01fff81fff81fff80fff8001f0000f0000e0000e0000f0000e0000e0",
        "7:0fff00fff81fff81fff80fff80fff8001f8000f0000f0000f0000e0001e0001e0001c0001c0003c000380003800038000780007800070000f0000f0000f0000f0000e0000e00",
        "+:00f0000f0000f0000f0000f0000f0000f0000f0000f0000f000fff83fffc3fffc3fffc3fffc3fffc3fffc0fff801f8001f8001f8001f8000f8001f8001f8001f8001f8001f00",
        "3:1ffe01fff01fff81fff81fff81fff81fff8000f800078000780007803ff807ff007ff007ff007ff003ff8000780007800078000f81fff81fff81fff81fff81fff81fff01ffe0",
        "4:000e0001e0003e0003e0007e000fe000fe001fe003fe003fe007de007de00f9e01f9e01f1f01fff81fff81fff81fff81fff81fff8001f0001f0001f0001f0001f0001e0001e0",
        "2:0ffe00fff00fff80fff80fff80fff80fff8000f8000f8001f8007f800ff803ff007fe00ffc00ff801fe001fc001f0001f0001f0001fff81fff81fff81fff81fff81fff81fff8",
        "1:00180003c0007c000fc000fc001fc003fc003fc003fc003fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc0",
        "1:003000070000f8000f8001f8001f8001f8001f8001f8000f8000f8000780007800078000780007800078000780007800078000780007800078000f8000f8000f800078000700",
        "3:07fc00ffe01ffe01fff00fff00fff007ff0000f00007000060000e0000e003fe003fc003fc003fe000fe0000e00006000060000e0000e007ff00fff01fff01fff00ffe007fc0",
        "8:03fc007fe00fff00fff00fff00fff00fff00f0f00e0700e0700e0700e07007fe003fe003fe007fe0070e00e0700e0700e0700f0700f8f00fff00fff00fff00fff007ff003fe0",
        "7:07fe007fe01fff01fff00fff007ff007ff0001e0000e0000e0001e0001c0001c0001c0003c00038000380003800038000780007000070000f0000f0000f0001f0001e0000e00",
        "+:00f0001f8001f8001f8001f8001f8001f8000f8000f8000f803fffc3fffc3fffc3fffc3fffc3fffc3fffc0fffc01f8001f8001f8001f8001f8001f8001f8001f8000f8000f80",
        "2:0fff01fff01fff81fff81fff81fff80fff800078000f8001f8007f801ff803ff007ff00ffc01ff801fe001fc001f0001f0001f0001fff81fff81fff81fff81fff81fff81fff8",
        "1:001c0003c0007c0007c000fc003fc003fc003fc003fc003fc000fc0007c000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc0",
        "0:03fc007fe00fff00fff01fff81fff81fff81f0f81e0f81e0f81e0f81f0f81f0f81f0f81f0f81f0f81f0f81f0f81f0f81f0f81f1f81fff81fff81fff81fff81fff00ffe007fe0",
        "7:1fff81fff81fff81fff81fff81fff81fff8000f8001f8001f0001f0003f0003e0003e0007e0007e0007e0007c000fc000fc000fc001f8001f8001f8001f0003f0003f0003f00",
        "5:03ff003ff007ff007ff007ff007ff007ff007c0007c0007c0007c0007ff007ff007ff007ff007ff003ff00003000030000300003007ff007ff007ff00fff00fff00fff00fff0",
        "1:003c0003c0007c000fc001fc003fc003fc003fc003fc003fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc0007c0",
        "4:000e0001e0003e0003e0007e000fe000fe001fe001fe003fe007fe007de00f9e01f9e01fff01fff81fff81fff81fff81fff81fff8001f0001f0001f0001f0001f0001f0000e0",
        "6:07ff00fff01fff01fff01fff01ffe01e0001e0001e0001e0001e0001ffe01fff01fff81fff81fff81fff81f0f81e0f81e0f81e0f81fff81fff81fff81fff81fff80fff007fe0",
        "8:07fe00fff00fff01fff81fff81fff81f0f81f0f81f0f81f0f81f0f80fff00fff007fe00fff00fff01fff81f0f81f0f81f0f81f0f81fff81fff81fff81fff81fff00fff007fe0",
        "8:07fe00fff00fff00fff80fff80fff00f0f00e0780e0700e0700e07006070077e007fe007fe0070e0060700e0700e0700e0700e0700f0f00fff00fff00fff00fff007ff007fe0",
        "2:07fe007ff007ff807ff807ff007ff0000f00007000070000f0000f0003f000fe003fc007f8007e000fc000f0000e0001e0001e0001f0001fff01fff01fff01fff81fff01fff0",
        "2:03fe007ff00fff80fff807ff807ff8000f80007800078000f8001f8003f000fe001fc007f0007e000fc000f0001f0001f0001e0001f0001fff01fff81fff81fff81fff80fff0",
        "+:00f0000f0000f0000f0000f0000f0000f0000f0000f0000f000fff83fffc3fffc3fffc3fffc3fffc3fffc0fff801f0001f0001f8001f8001f8001f0001f0801f8001f8000f00",
        "3:1fff01fff01fff81fff81fff81fff81fff80007800078000780007803ff807ff007ff007ff007ff8000f8000780007800078000f81fff81fff81fff81fff81fff81fff01fff0",
        "3:1fff01fff01fff81fff81fff81fff81fff80007800078000780007803ff807ff007fe007ff007ff8000f800078000f8000f8000f81fff81fff81fff81fff81fff81fff01fff0",
        "7:1fff81fff81fff81fff81fff81fff81fff8001f8001f8001f8001f0001f0003f0003e0003e0007e0007c0007c0007c000f8000f8000f8001f8001f8001f0001f0003f0003f00",
        "1:00180003c0007c000ec001ec003cc003fc003fc003fc003fc003fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000f80",
        "5:1fff81fff81eff81fff817ff817ff81fff81f8001f0001f0001f0001fff01fff81fff81fff81fff80fff8000780007800078000f80fff81fff81fff81fff81fff81fff00ffe0",
        "8:07ff00fff01fff81fff81fff81fff81fff81f0f81f0f81f0f81f0f81fff80fff80fff007ff00fff01fff81f0781f0781f0781f0781f0f81fff81fff81fff80fff00fff007fe0",
        "1:001c0003c0007c000fc001fc003fc003fc0037c003fc003fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc0",
        "2:07fe007ff007ff807ff807ff807ff000df0000700007800070000f0007f000fe003fc007f8007f0007c000f0000e0000e0000e0000fc800fff01fff81fff81fff81fff007ff0",
        "1:0030000380007800078000f8001f8001f8001f8000f8000f8000780007800078000780007800078000780007800078000780007800078000780007800078000f800078000780",
        "8:03fe007ff00fff80fff80fff80fff80fff80f0780e0780e078060700707007fe003fe007fe007fe007070060780e0780e0780f0780fff80fff80fff80fff80fff807ff003fe0",
        "1:003c0003c0007c000fc001fc003fc003bc003bc003bc003bc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc0",
        "5:0fff01fff81fff81fff81fff81fff81fff81f0001f0001f0001f0001fff01fff81fff81fff81fff80fff8000780007800078000780fff81fff81fff81fff81fff81fff01ffe0",
        "8:07ff00fff01bff81bff81fff81fff81fff81f0f81f0f81f0f81f0f81fff80fff80fff0073f00f7f00fff81f0781f0781f0781f0781f0f81fff81fff81fff80fff80fff007fe0",
        "1:001c0003400074000fc001dc0039c0039c0039c0039c0039c0009c000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc0",
        "6:0ffe00fff01fff01fff01fff01ffe01f0001e0001e0001e0001e0001e0001fd001ffe01fff01f1f01e0f01e0701e0701e0701e0701f0f01fff01fff01fff01fff00fff00ffe0",
        "7:07ff00fff01fff01fff80fff80fff0001f0000f0000e0000e0000e0001e0001e0001c0003c0003c0003c0003800078000780007800078000f0000f0001f0001f0001f0001e00",
        "4:001c0001e0003e0003e0007e0007e000fe000fe001de003ce0038e0078e00f0e01e0e01e0e01e1e01fff81fff81fff81fff81fff8063f0000f0000e0000e0000e0000e0000e0",
        "8:07fc007fe00fff00fff00fff00fff80fbf00e0700e0700e0700e0700606007fe007fe007fe007fe0060600e0700e0700e0700e0700fff00fff00fff01fff00fff007ff007fe0",
        "7:0ffe00fff01fff81fff80fff80fff000ff0000f0000e0000e0000e0000e0001c0001c0003c0003c0003c00038000780007800078000f0000f0000f0001f0001f0001e0001e00",
        "2:07fc007fe00fff00fff007ff007ff0027f0000f000070000f0001f0007e001fe003fc007f8007e000fc000f0001e0001e0001e0001f8c01fff01fff01fff01fff81fff00ffe0",
        "+:00f8001f8001f8001f8001b8001b8001f8001f8001f8001f803fffc3fffc3e7fc3fffc3fffc3fffc3fffc3fff800f0000f0000f0000f0000f0000f0000f0000f0001f0001f00",
        "6:0fffc0fffc1fffc1fe781fff81bffc3f8003f0001f0001f0001f0001fff01fff81fffc1fffc1fffc1fffc1f0fc1f07c1f07c1f07c1f07c1fffc1fffc1fffc0fff80fff80fff0",
        "3:0ffe03fff03fff83fff8317fc3b7f83fff80fff8000f8000f8000f807ff807ff007ff007ff007ff007ff0000780007800078000780fff81fff81fff81fff81fff01fff01fff0",
        "2:0fff01fff81fffc19c7c193fc1fffc0fffc000fc001fc003fc007fc01ffc03ff807ff00ffe00ff801fe001f8001f0001f0003f0001fff03fff83fff83fffc3fffc3fffc3fffc",
        "7:3dffc38ffc3fffc1fc3c1fffc1fffc1fffc001fc001fc001fc001f8001f8003f0003f0003f0003e0003e0007e0007c0007c0007c000f8000f8000f8000f8001f0001f0001f00",
        "3:1ffe01fff01fff01fff81dff81fff81ffd8000f8000f8000f8000f803ff807ff007ff0043e004ff003ff0000f8000f8000f8000f81fff81fff81fff81fff81fff01fff01ffe0",
        "1:003c0007c0007c000fc001fc003fc003fc003fc003fc003fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc000fc0",
        "6:07ff80fff80fff81bff81fff81fff81fff01f0001f0001f0001f0001ffe01fff01fff81fff81fff81fff81fff81f0781f0781f0781f0f81fff81fff81fff80fff80fff007fe0",
        "3:1fff03fff81fff81fffc1fffc1fffc1fffc000fc0007c0007c0007c03ffc07ff8077f0073f007ff003ff8000780007800078000780fff81fff81fff81fff81fff81fff01fff0",
        "2:07ff007ff007ff007ff807ff807ff8000f80007800070000f0000f0007f000fe001fc003f8007e000fc000f0000e0000e0000e0000f0000fff00fff01fff81fff80fff80fff0",
        "1:0038000380007800078000f8001f8001f8001f8000f8000f80007800078000780007800078000780007800078000780007800078000780007800078000780007800078000780",
        "8:07fe00ffe00fff01fff01fff01fff01f0f01e0701e0701e0700e0700e060079e007fe007fe0071e00e0600e0701e0701e0701e0701f0f01fff01fff01fff00fff00ffe00ffe0",
        "3:07fe00fff00fff80fff80fff807ff8000f800078000780007800078000f001fe001fe001fe001fe0000f000078000780007800078000f807ff80fff80fff80fff80fff007fe0",
        "9:07fe007ff80fff80fff81fff81fff81f0f80e0780e0780e0781e0781f0780f8f80fff807ff8001f80007800078000780007800078000f807ff807ff80fff80fff80fff807fe0",
        "6:07fe00fff01fff01fff01fff01ffe01f0001e0001e0001e0001e0001e0001fb001fff01fff81f9f81f0781e0781e0781e0781e0781f0f81fff81fff81fff81fff80fff00ffe0",
        "+:00e0001f0001f0001f8001f8001f8001f8001f8001f8001f800df803fffc3fffc3bffc3fffc3fcfc3fffc0fff000f0000f0000f0000f0000f0000f0000f0000f0000f0000f00",
        "5:1fff81fff819ff819ff819ff81bff81fff81f8801f0001f0001f0001dfe01dff81dff81dff81fff80fff8000780007800078000f80fff81fff81f7f81fff81fff81fff00ffe0",
        "6:07ff80fbf80fff81dff81ffb81fff81f9e01f0001f0001f0001f0001ffe01fff01fff81fff81fff81fff81fff81f0781f0781f0781f0f81fff81fff81fff80fff807ff007fe0",
        "9:07ff009ff019ff81fff81fff81eff81f3f81f0f81f0f81f0f81ffd81ff981fff81fff81fff80fff807ff8000f8000f8000f8000f8000f80fff80fff80fff80fff00bff00ffe0",
        "4:00020001f0003f0003f0007f0007f000df001ff001ff003ff003ff007ff007df00d9f01d9f01fff81fff81fff81fff81fff81fff80fff8001f0001e0001f0001f0001f0001e0",
        "3:07fe00ffe00fff00fff00fff007ff0000f000070000700007000070000e003fe003fc003fc003fe0000e000070000700007000070000f007ff00fff00fff01fff00fff00ffe0",
        "9:07fe007ff80fff81fff81fff81fff81f0f81f0780e0781e0781e0780f0780fff80fff807ff8001f80007800078000780007800078000f807ff807ff80fff80fff80fff807ff0",
        "6:07fe00fff81fff81fff01fff01fff01f0001e0001e0001e0001e0001e0001fa001fff01fff81f1f81e0781e0781e0781e0781e0781f0f81fff81fff81fff81fff80fff00ffe0",
        "+:01f8001f800198001980019800198001f8001f8001f8001f803fdfc3fffc3fffc3ff9c3ffbc3fffc3fffc0fff800f0000f0000f0000f0020f0000f0000f0000f0000f0000f00",
        "5:0fff81fdf81fff81fff81fff81fff81fff81f0001f0001f0001f0001fff01fff81dff81fff81fff80fff8000780007800078000f80fff81fff81fff81fff81fff81fff00ffe0",
        "6:07ff00fff819ff81fff81fc781fff81f8001f0001f0001f0001f0001ffe01fff01fff81fff81fff81fff81fff81f0781f0781f0781f0f81fff81fff81fff80fff00fff007fe0",
        "9:0fff00fff018ff81fff81ff381ffb81f0f81f0f81f0f81f0f81fff81bff81bff81fff81fff80fff807ff8000f8000f8000f8000f8000f80fff80fff80fff80fff00ffe00ffe0",
        "4:001f0003f0003f0003f0007f000ff000ff001ff003ff003ff007ff007df00fdf01f9f01f1f01fff81fff81fff81fff81fff81fff8001f0000f0001f0001f0001f0001f0001f0",
    )
}
