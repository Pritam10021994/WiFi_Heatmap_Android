package com.marquis.wifitest.protocol

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Minimal dependency-free PDF writer (A4, Helvetica / Helvetica-Bold, text, lines, filled rectangles).
 * Coordinates are in points from the TOP-LEFT corner. Shared by the tester and Master apps.
 */
class SimplePdf(val pageWidth: Double = 595.0, val pageHeight: Double = 842.0) {
    private val pages = ArrayList<StringBuilder>()
    private var cur: StringBuilder? = null

    val pageCount: Int get() = pages.size

    fun newPage() { cur = StringBuilder().also { pages += it } }

    /** Re-open an existing page (0-based) to draw on it, e.g. for "Page x of n" footers. */
    fun goto(index: Int) { cur = pages[index] }

    private fun out(): StringBuilder = cur ?: StringBuilder().also { cur = it; pages += it }

    private fun f(v: Double) = String.format(Locale.US, "%.2f", v)
    private fun rgb(c: Int) = "${f(((c shr 16) and 0xff) / 255.0)} ${f(((c shr 8) and 0xff) / 255.0)} ${f((c and 0xff) / 255.0)}"

    fun rect(x: Double, y: Double, w: Double, h: Double, fill: Int? = null, stroke: Int? = null, lineWidth: Double = 0.6) {
        val o = out()
        val py = pageHeight - y - h
        if (fill != null) o.append("${rgb(fill)} rg ${f(x)} ${f(py)} ${f(w)} ${f(h)} re f\n")
        if (stroke != null) o.append("${rgb(stroke)} RG ${f(lineWidth)} w ${f(x)} ${f(py)} ${f(w)} ${f(h)} re S\n")
    }

    fun line(x1: Double, y1: Double, x2: Double, y2: Double, color: Int = 0xD1D5DB, width: Double = 0.6) {
        out().append("${rgb(color)} RG ${f(width)} w ${f(x1)} ${f(pageHeight - y1)} m ${f(x2)} ${f(pageHeight - y2)} l S\n")
    }

    /** [y] is the text baseline from the top. */
    fun text(x: Double, y: Double, s: String, size: Double = 10.0, bold: Boolean = false, color: Int = 0x111827) {
        out().append("BT /${if (bold) "F2" else "F1"} ${f(size)} Tf ${rgb(color)} rg ${f(x)} ${f(pageHeight - y)} Td (${escape(s)}) Tj ET\n")
    }

    fun textRight(xRight: Double, y: Double, s: String, size: Double = 10.0, bold: Boolean = false, color: Int = 0x111827) =
        text(xRight - width(s, size, bold), y, s, size, bold, color)

    /** Draws [s] wrapped to [maxWidth]; returns the y after the last line. */
    fun paragraph(x: Double, y: Double, s: String, maxWidth: Double, size: Double = 9.0, bold: Boolean = false, color: Int = 0x374151, leading: Double = 1.3): Double {
        var yy = y
        for (l in wrap(s, maxWidth, size, bold)) { text(x, yy, l, size, bold, color); yy += size * leading }
        return yy
    }

    fun wrap(s: String, maxWidth: Double, size: Double, bold: Boolean = false): List<String> {
        val out = ArrayList<String>()
        for (para in clean(s).split('\n')) {
            var line = ""
            for (word in para.split(' ')) {
                val cand = if (line.isEmpty()) word else "$line $word"
                if (width(cand, size, bold) <= maxWidth) { line = cand; continue }
                if (line.isNotEmpty()) out += line
                var w = word
                while (width(w, size, bold) > maxWidth && w.length > 1) {
                    var k = w.length
                    while (k > 1 && width(w.take(k), size, bold) > maxWidth) k--
                    out += w.take(k); w = w.drop(k)
                }
                line = w
            }
            out += line
        }
        return out
    }

    fun fit(s: String, maxWidth: Double, size: Double, bold: Boolean = false): String {
        val c = clean(s)
        if (width(c, size, bold) <= maxWidth) return c
        var k = c.length
        while (k > 0 && width(c.take(k) + "...", size, bold) > maxWidth) k--
        return c.take(k) + "..."
    }

    fun width(s: String, size: Double, bold: Boolean = false): Double =
        clean(s).sumOf { ch -> (if (ch.code in 32..126) HELV[ch.code - 32] else 556).toDouble() } * size / 1000.0 * (if (bold) 1.06 else 1.0)

    fun bytes(): ByteArray {
        if (pages.isEmpty()) newPage()
        val bos = ByteArrayOutputStream()
        val offsets = ArrayList<Int>()
        fun w(s: String) = bos.write(s.toByteArray(Charsets.ISO_8859_1))
        fun obj(body: String) { offsets += bos.size(); w("${offsets.size} 0 obj\n$body\nendobj\n") }
        w("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")
        val n = pages.size
        // 1 catalog, 2 pages, 3 F1, 4 F2, then (page, content) pairs
        obj("<< /Type /Catalog /Pages 2 0 R >>")
        val kids = (0 until n).joinToString(" ") { "${5 + it * 2} 0 R" }
        obj("<< /Type /Pages /Kids [ $kids ] /Count $n >>")
        obj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
        obj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
        for (i in 0 until n) {
            obj("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${f(pageWidth)} ${f(pageHeight)}] " +
                "/Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents ${6 + i * 2} 0 R >>")
            val content = pages[i].toString().toByteArray(Charsets.ISO_8859_1)
            offsets += bos.size()
            w("${offsets.size} 0 obj\n<< /Length ${content.size} >>\nstream\n")
            bos.write(content)
            w("\nendstream\nendobj\n")
        }
        val xref = bos.size()
        val sb = StringBuilder("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { sb.append(String.format(Locale.US, "%010d 00000 n \n", it)) }
        sb.append("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        w(sb.toString())
        return bos.toByteArray()
    }

    companion object {
        /** Map characters Helvetica/WinAnsi cannot show to safe equivalents. */
        fun clean(s: String): String {
            val sb = StringBuilder()
            for (ch in s) {
                when (ch) {
                    '≥' -> sb.append(">="); '≤' -> sb.append("<="); '→' -> sb.append("->"); '←' -> sb.append("<-")
                    '–', '—', '−' -> sb.append('-'); '×' -> sb.append('x'); '…' -> sb.append("..."); '·' -> sb.append(" - ")
                    '“', '”' -> sb.append('"'); '‘', '’' -> sb.append('\''); '✓' -> sb.append("OK"); '✗' -> sb.append("X")
                    '↓' -> sb.append("DL"); '↑' -> sb.append("UL"); '∞' -> sb.append("inf"); '\t' -> sb.append(' ')
                    else -> if (ch.code in 32..126 || ch == '\n') sb.append(ch) else if (ch.code in 160..255) sb.append(ch) else sb.append('?')
                }
            }
            return sb.toString()
        }

        private fun escape(s: String) = clean(s).replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)").replace("\n", " ")

        /** Helvetica glyph widths for ASCII 32..126 (1/1000 em). */
        private val HELV = intArrayOf(
            278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278,
            556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 278, 278, 584, 584, 584, 556,
            1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722, 778,
            667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556,
            333, 556, 556, 500, 556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556,
            556, 556, 333, 500, 278, 556, 500, 722, 500, 500, 500, 334, 260, 334, 584,
        )
    }
}
