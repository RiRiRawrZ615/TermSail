package app.termsail

import java.util.Locale

/**
 * VT100/xterm terminal screen model with a built-in byte-stream parser.
 * Synchronization contract: callers must hold synchronized(buffer) for feed/resize/read.
 */
class TerminalBuffer(initialCols: Int, initialRows: Int, maxScrollbackIn: Int) {

    interface Listener {
        fun onBell() {}
        fun onTitle(title: String) {}
        fun onReply(text: String) {}
        fun onClipboard(text: String) {}
    }

    companion object {
        const val SPACE = 32
        const val FG_DEFAULT = -1
        const val BG_DEFAULT = -2
        const val A_BOLD = 1
        const val A_ITALIC = 2
        const val A_UNDERLINE = 4
        const val A_INVERSE = 8
        const val A_FAINT = 16
        const val A_HIDDEN = 32
        const val RGB_FLAG = 0x1000000
    }

    class LineData(val cols: Int) {
        val codes = IntArray(cols) { SPACE }
        val fg = IntArray(cols) { FG_DEFAULT }
        val bg = IntArray(cols) { BG_DEFAULT }
        val attr = IntArray(cols)
        var wrapped = false
        fun fillBlank(pen: Pen) {
            codes.fill(SPACE)
            fg.fill(pen.fg); bg.fill(pen.bg)
            attr.fill(pen.attr and A_UNDERLINE)
            wrapped = false
        }
    }

    class Pen {
        var fg = FG_DEFAULT
        var bg = BG_DEFAULT
        var attr = 0
        fun copyFrom(p: Pen) { fg = p.fg; bg = p.bg; attr = p.attr }
    }

    var listener: Listener? = null

    var cols = initialCols.coerceAtLeast(2); private set
    var rows = initialRows.coerceAtLeast(2); private set
    var maxScrollback = maxScrollbackIn.coerceAtLeast(1); private set

    private var screenRows = Array(rows) { LineData(cols) }
    private val back = ArrayDeque<LineData>()

    var cursorRow = 0; private set
    var cursorCol = 0; private set
    var scrollTop = 0; private set
    var scrollBottom = rows - 1; private set
    var pen = Pen(); private set

    var wrapPending = false; private set
    var cursorVisible = true
    var autoWrap = true
    var appCursorKeys = false
    var bracketedPaste = false
    var originMode = false
    var screenReverse = false
    var altActive = false

    var windowTitle = ""

    var fgOverride: Int? = null
    var bgOverride: Int? = null
    val paletteOverride = IntArray(256) { -1 }

    // alt buffer save state
    private var savedRows: Array<LineData>? = null
    private var savedBack: ArrayDeque<LineData>? = null
    private var savedCols = 0
    private var savedTop = 0
    private var savedBottom = 0
    private var savedRow = 0
    private var savedCol = 0
    private val savedPen = Pen()

    // parser state
    private val S_GROUND = 0; private val S_ESC = 1; private val S_ESC_CS = 2
    private val S_CSI_ENTRY = 3; private val S_CSI_PARAM = 4; private val S_CSI_INTER = 5
    private val S_CSI_IGNORE = 6; private val S_OSC = 7; private val S_OSC_ESC = 8
    private val S_DCS = 9; private val S_DCS_ESC = 10
    private var state = S_GROUND
    private val params = ArrayList<Int>(8)
    private var curParam = 0
    private var curHas = false
    private var priv = false
    private var pendingCs = 0
    private var osc = StringBuilder()

    // charset selection (G0/G1) with the DEC line-drawing graphics set
    private var lineG0 = false
    private var lineG1 = false
    private var siG1 = false

    private var tabStops: BooleanArray? = null
    private var lastPrinted = -1

    private var decAcc = 0
    private var decLeft = 0

    val backSize: Int get() = back.size
    val totalLines: Int get() = back.size + rows

    // ------------------------------------------------------------------ feed

    fun feedText(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        feed(b, 0, b.size)
    }

    fun feed(data: ByteArray, offset: Int, length: Int) {
        synchronized(this) {
            var i = offset
            val end = offset + length
            while (i < end) {
                val b = data[i].toInt() and 0xFF
                i++
                if (decLeft > 0) {
                    if (b >= 0x80 && b < 0xC0) {
                        decAcc = (decAcc shl 6) or (b and 0x3F)
                        if (--decLeft == 0) step(decAcc)
                    } else {
                        decLeft = 0
                        step(0xFFFD)
                    }
                } else {
                    when {
                        b < 0x80 -> step(b)
                        b < 0xC0 -> {}
                        b < 0xE0 -> { decAcc = b and 0x1F; decLeft = 1 }
                        b < 0xF0 -> { decAcc = b and 0x0F; decLeft = 2 }
                        b < 0xF8 -> { decAcc = b and 0x07; decLeft = 3 }
                        else -> step(0xFFFD)
                    }
                }
            }
        }
    }

    private fun step(cp: Int) {
        when (state) {
            S_GROUND -> when {
                cp == 0x1b -> { state = S_ESC }
                cp < 0x20 -> control(cp)
                cp == 0x7f -> {}
                cp in 0x80..0x9f -> c1(cp)
                else -> put(cp)
            }
            S_ESC -> when (cp.toChar()) {
                '[' -> enterCsi()
                ']' -> { osc.setLength(0); state = S_OSC }
                'P' -> state = S_DCS
                '_' -> state = S_GROUND
                '(' -> { pendingCs = 0; state = S_ESC_CS }
                ')' -> { pendingCs = 1; state = S_ESC_CS }
                '7' -> { saveCursor(); state = S_GROUND }
                '8' -> { restoreCursor(); state = S_GROUND }
                'D' -> { lineFeed(); state = S_GROUND }
                'E' -> { lineFeed(); cursorCol = 0; state = S_GROUND }
                'M' -> { reverseIndex(); state = S_GROUND }
                'H' -> { setTabStop(); state = S_GROUND }
                'c' -> { resetHard(); state = S_GROUND }
                '=' -> { appCursorKeys = true; state = S_GROUND }
                '>' -> { appCursorKeys = true; state = S_GROUND }
                '<' -> { appCursorKeys = false; state = S_GROUND }
                else -> state = S_GROUND
            }
            S_ESC_CS -> {
                when (cp.toChar()) {
                    '0' -> setCharset(pendingCs, true)
                    'B' -> setCharset(pendingCs, false)
                    else -> setCharset(pendingCs, false)
                }
                state = S_GROUND
            }
            S_CSI_ENTRY -> when {
                cp.toChar() == '?' -> priv = true
                cp in 0x30..0x39 -> { curParam = cp - 0x30; curHas = true; state = S_CSI_PARAM }
                cp.toChar() == ';' || cp.toChar() == ':' -> { params.add(0); state = S_CSI_PARAM }
                cp in 0x20..0x2f -> { pushParam(); state = S_CSI_INTER }
                cp in 0x3c..0x3f -> { priv = true; state = S_CSI_INTER }
                cp in 0x40..0x7e -> { csiFinal(cp); state = S_GROUND }
                else -> state = S_CSI_IGNORE
            }
            S_CSI_PARAM -> when {
                cp in 0x30..0x39 -> {
                    if (curParam < 100000) curParam = curParam * 10 + (cp - 0x30)
                    curHas = true
                }
                cp.toChar() == ';' || cp.toChar() == ':' -> pushParam()
                cp in 0x20..0x2f -> { pushParam(); state = S_CSI_INTER }
                cp in 0x3c..0x3f -> { pushParam(); state = S_CSI_INTER }
                cp in 0x40..0x7e -> {
                    if (curHas) { params.add(curParam); curHas = false }
                    csiFinal(cp); state = S_GROUND
                }
                else -> state = S_CSI_IGNORE
            }
            S_CSI_INTER -> when {
                cp in 0x20..0x3f -> {}
                cp in 0x40..0x7e -> {
                    if (curHas) { params.add(curParam); curHas = false }
                    csiFinal(cp); state = S_GROUND
                }
                else -> state = S_CSI_IGNORE
            }
            S_CSI_IGNORE -> if (cp in 0x40..0x7e) state = S_GROUND
            S_OSC -> when {
                cp == 0x07 -> { finishOsc(); state = S_GROUND }
                cp == 0x9c -> { finishOsc(); state = S_GROUND }
                cp == 0x1b -> state = S_OSC_ESC
                else -> { if (osc.length < 4096) osc.appendCodePoint(cp) }
            }
            S_OSC_ESC -> {
                if (cp == 0x5c) { finishOsc(); state = S_GROUND }
                else {
                    if (osc.length < 4096) osc.appendCodePoint(0x1b)
                    if (osc.length < 4096) osc.appendCodePoint(cp)
                    state = S_OSC
                }
            }
            S_DCS -> if (cp == 0x1b) state = S_DCS_ESC
            S_DCS_ESC -> state = if (cp == 0x5c) S_GROUND else S_DCS
        }
    }

    private fun c1(cp: Int) {
        when (cp) {
            0x9b -> enterCsi()
            0x9d -> { osc.setLength(0); state = S_OSC }
            0x9c -> state = S_GROUND
            0x90 -> state = S_DCS
            else -> {}
        }
    }

    private fun enterCsi() {
        params.clear(); curParam = 0; curHas = false; priv = false; state = S_CSI_ENTRY
    }

    private fun pushParam() {
        params.add(if (curHas) curParam else 0)
        curParam = 0; curHas = false
    }

    private fun pa(i: Int, def: Int): Int = params.getOrNull(i) ?: def

    private fun setCharset(which: Int, graphics: Boolean) {
        if (which == 0) lineG0 = graphics else lineG1 = graphics
    }

    // ------------------------------------------------------------------ CSI

    private fun csiFinal(cp: Int) {
        when (cp.toChar()) {
            'A' -> moveTo((cursorRow - pa(0, 1)).coerceAtLeast(scrollTop), cursorCol)
            'B', 'e' -> moveTo((cursorRow + pa(0, 1)).coerceAtMost(scrollBottom), cursorCol)
            'C' -> moveTo(cursorRow, (cursorCol + pa(0, 1)).coerceAtMost(cols - 1))
            'D' -> moveTo(cursorRow, (cursorCol - pa(0, 1)).coerceAtLeast(0))
            'a', 'f', 'H' -> {
                var r = pa(0, 1) - 1
                val c = pa(1, 1) - 1
                if (originMode) r += scrollTop
                moveTo(r, c)
            }
            'd' -> {
                var r = pa(0, 1) - 1
                if (originMode) r += scrollTop
                moveTo(r, cursorCol)
            }
            'G' -> moveTo(cursorRow, pa(0, 1) - 1)
            'J' -> eraseDisplay(pa(0, 0))
            'K' -> eraseLine(pa(0, 0))
            'L' -> insertLines(pa(0, 1))
            'M' -> deleteLines(pa(0, 1))
            '@' -> insertChars(pa(0, 1))
            'P' -> deleteChars(pa(0, 1))
            'X' -> eraseChars(pa(0, 1))
            'S' -> scrollRegionUp(pa(0, 1))
            'T' -> scrollRegionDown(pa(0, 1))
            'r' -> {
                val t = pa(0, 1) - 1
                val b = pa(1, rows) - 1
                setRegion(t, b)
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'm' -> sgr()
            'n' -> when (pa(0, 1)) {
                6 -> {
                    val r = cursorRow - (if (originMode) scrollTop else 0) + 1
                    listener?.onReply("\u001b[${r};${cursorCol + 1}R")
                }
                5 -> listener?.onReply("\u001b[0n")
            }
            'c' -> listener?.onReply("\u001b[?62;1;2;4;6;9c")
            'h' -> setModes(true)
            'l' -> setModes(false)
            'g' -> when (pa(0, 0)) {
                0 -> tabStops?.set(cursorCol.coerceAtMost(cols - 1), false)
                3 -> tabStops = null
            }
            'b' -> {
                if (lastPrinted >= 0) {
                    val n = pa(0, 1).coerceIn(1, 2000)
                    repeat(n) { put(lastPrinted) }
                }
            }
            else -> {}
        }
        params.clear()
    }

    private fun setModes(on: Boolean) {
        for (p in params) {
            if (priv) when (p) {
                1 -> appCursorKeys = on
                5 -> screenReverse = on
                6 -> { originMode = on; moveTo(0, 0) }
                7 -> autoWrap = on
                25 -> cursorVisible = on
                1049 -> if (on) enterAlt() else exitAlt()
                1047 -> if (on) enterAlt() else exitAlt()
                1048 -> if (on) saveCursor() else restoreCursor()
                else -> {}
            } else when (p) {
                25 -> cursorVisible = on
                2004 -> bracketedPaste = on
                else -> {}
            }
        }
    }

    private fun sgr() {
        if (params.isEmpty()) { pen = Pen(); return }
        var i = 0
        while (i < params.size) {
            val p = params[i]; i++
            when (p) {
                0 -> pen = Pen()
                1 -> pen = clonePen().also { it.attr = it.attr or A_BOLD }.also { pen = it }
                2 -> pen.attr = pen.attr or A_FAINT
                3 -> pen.attr = pen.attr or A_ITALIC
                4 -> pen.attr = pen.attr or A_UNDERLINE
                7 -> pen.attr = pen.attr or A_INVERSE
                8 -> pen.attr = pen.attr or A_HIDDEN
                22 -> pen.attr = pen.attr and A_BOLD.inv() and A_FAINT.inv()
                23 -> pen.attr = pen.attr and A_ITALIC.inv()
                24 -> pen.attr = pen.attr and A_UNDERLINE.inv()
                27 -> pen.attr = pen.attr and A_INVERSE.inv()
                28 -> pen.attr = pen.attr and A_HIDDEN.inv()
                39 -> pen.fg = FG_DEFAULT
                49 -> pen.bg = BG_DEFAULT
                in 30..37 -> pen.fg = p - 30
                in 40..47 -> pen.bg = p - 40
                in 90..97 -> pen.fg = p - 90 + 8
                in 100..107 -> pen.bg = p - 100 + 8
                38 -> {
                    if (i < params.size) {
                        val mode = params[i]; i++
                        if (mode == 5 && i < params.size) pen.fg = params[i++].coerceIn(0, 255)
                        else if (mode == 2 && i + 2 < params.size) {
                            val r = params[i++]; val g = params[i++]; val b = params[i++]
                            pen.fg = RGB_FLAG or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
                        }
                    }
                }
                48 -> {
                    if (i < params.size) {
                        val mode = params[i]; i++
                        if (mode == 5 && i < params.size) pen.bg = params[i++].coerceIn(0, 255)
                        else if (mode == 2 && i + 2 < params.size) {
                            val r = params[i++]; val g = params[i++]; val b = params[i++]
                            pen.bg = RGB_FLAG or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
                        }
                    }
                }
                58, 65 -> {
                    if (i < params.size) {
                        val mode = params[i]; i++
                        if (mode == 5 && i < params.size) i++
                        else if (mode == 2) i = (i + 3).coerceAtMost(params.size)
                    }
                }
                else -> {}
            }
        }
    }

    private fun clonePen(): Pen = Pen().also { it.copyFrom(pen) }

    // ------------------------------------------------------------------ edits

    private fun moveTo(r: Int, c: Int) {
        cursorRow = r.coerceIn(0, rows - 1)
        cursorCol = c.coerceIn(0, cols - 1)
        wrapPending = false
    }

    private fun saveCursor() {
        savedRow = cursorRow; savedCol = cursorCol; savedPen.copyFrom(pen)
    }

    private fun restoreCursor() {
        moveTo(savedRow, savedCol); pen.copyFrom(savedPen)
    }

    private fun setRegion(t: Int, b: Int) {
        val top = t.coerceIn(0, rows - 1)
        val bot = b.coerceIn(0, rows - 1)
        if (top >= bot) return
        scrollTop = top; scrollBottom = bot
        moveTo(0, 0)
    }

    private fun lineFeed() {
        wrapPending = false
        if (cursorRow == scrollBottom) scrollRegionUp(1) else cursorRow++
    }

    private fun reverseIndex() {
        wrapPending = false
        if (cursorRow == scrollTop) scrollRegionDown(1) else cursorRow--
    }

    private fun scrollRegionUp(n: Int) {
        repeat(n.coerceIn(1, rows)) {
            val dropped = screenRows[scrollTop]
            for (r in scrollTop until scrollBottom) screenRows[r] = screenRows[r + 1]
            screenRows[scrollBottom] = LineData(cols).apply { fillBlank(pen) }
            if (scrollTop == 0 && scrollBottom == rows - 1 && !altActive) {
                back.addLast(dropped)
                while (back.size > maxScrollback) back.removeFirst()
            }
        }
    }

    private fun scrollRegionDown(n: Int) {
        repeat(n.coerceIn(1, rows)) {
            for (r in scrollBottom downTo scrollTop + 1) screenRows[r] = screenRows[r - 1]
            screenRows[scrollTop] =
                if (scrollTop == 0 && back.isNotEmpty() && !altActive) back.removeLast()
                else LineData(cols).apply { fillBlank(pen) }
        }
    }

    private fun insertLines(n: Int) {
        if (cursorRow > scrollBottom) return
        wrapPending = false
        repeat(n.coerceIn(1, scrollBottom - cursorRow + 1)) {
            val dropped = screenRows[scrollBottom]
            for (r in scrollBottom downTo cursorRow + 1) screenRows[r] = screenRows[r - 1]
            screenRows[cursorRow] = LineData(cols).apply { fillBlank(pen) }
            if (cursorRow == 0 && scrollBottom == rows - 1 && !altActive) {
                back.addLast(dropped)
                while (back.size > maxScrollback) back.removeFirst()
            }
        }
    }

    private fun deleteLines(n: Int) {
        if (cursorRow > scrollBottom) return
        wrapPending = false
        repeat(n.coerceIn(1, scrollBottom - cursorRow + 1)) {
            for (r in cursorRow until scrollBottom) screenRows[r] = screenRows[r + 1]
            screenRows[scrollBottom] = LineData(cols).apply { fillBlank(pen) }
        }
    }

    private fun eraseCells(line: LineData, from: Int, to: Int) {
        val a = maxOf(0, from); val z = minOf(cols, to)
        for (i in a until z) {
            line.codes[i] = SPACE
            line.fg[i] = pen.fg; line.bg[i] = pen.bg
            line.attr[i] = pen.attr and A_UNDERLINE
        }
    }

    private fun eraseLine(mode: Int) {
        val line = screenRows[cursorRow]
        when (mode) {
            0 -> eraseCells(line, cursorCol, cols)
            1 -> eraseCells(line, 0, cursorCol + 1)
            else -> eraseCells(line, 0, cols)
        }
        wrapPending = false
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                eraseLine(0)
                for (r in cursorRow + 1 until rows) eraseCells(screenRows[r], 0, cols)
            }
            1 -> {
                for (r in 0 until cursorRow) eraseCells(screenRows[r], 0, cols)
                eraseLine(1)
            }
            2, 3 -> {
                for (r in 0 until rows) eraseCells(screenRows[r], 0, cols)
                if (mode == 3) back.clear()
            }
        }
        wrapPending = false
    }

    private fun insertChars(n: Int) {
        val line = screenRows[cursorRow]
        val nn = n.coerceIn(0, cols - cursorCol)
        if (nn <= 0) return
        for (i in cols - 1 downTo cursorCol + nn) copyCell(line, i - nn, i)
        eraseCells(line, cursorCol, cursorCol + nn)
    }

    private fun deleteChars(n: Int) {
        val line = screenRows[cursorRow]
        val nn = n.coerceIn(0, cols - cursorCol)
        if (nn <= 0) return
        for (i in cursorCol until cols - nn) copyCell(line, i + nn, i)
        eraseCells(line, cols - nn, cols)
    }

    private fun eraseChars(n: Int) {
        eraseCells(screenRows[cursorRow], cursorCol, cursorCol + n)
    }

    private fun copyCell(line: LineData, src: Int, dst: Int) {
        line.codes[dst] = line.codes[src]
        line.fg[dst] = line.fg[src]
        line.bg[dst] = line.bg[src]
        line.attr[dst] = line.attr[src]
    }

    // ------------------------------------------------------------------ print

    private fun put(cp: Int) {
        val g = glyphFor(cp)
        if (g == 0) return
        val w = widthOf(g)
        if (w == 0) return
        lastPrinted = cp
        if (!autoWrap && cursorCol >= cols - 1) {
            writeCell(g, 1)
            cursorCol = cols - 1
            wrapPending = false
            return
        }
        if (wrapPending) {
            wrapPending = false
            lineFeed()
            cursorCol = 0
        } else if (w == 2 && cursorCol == cols - 1) {
            lineFeed()
            cursorCol = 0
        }
        writeCell(g, w)
        val nc = cursorCol + w
        if (nc >= cols) {
            cursorCol = cols - 1
            wrapPending = true
            // Mark the line as soft-wrapped: resize re-chunking relies on this flag to
            // distinguish logical lines from physical rows. Without it, every resize
            // (e.g. keyboard show/hide) re-wrapped already-wrapped lines at the wrong
            // offsets, mangling content on screen.
            screenRows[cursorRow].wrapped = true
        } else cursorCol = nc
    }

    private fun writeCell(g: Int, w: Int) {
        val line = screenRows[cursorRow]
        line.codes[cursorCol] = g
        line.fg[cursorCol] = pen.fg
        line.bg[cursorCol] = pen.bg
        line.attr[cursorCol] = pen.attr
        if (w == 2 && cursorCol + 1 < cols) {
            line.codes[cursorCol + 1] = SPACE
            line.fg[cursorCol + 1] = pen.fg
            line.bg[cursorCol + 1] = pen.bg
            line.attr[cursorCol + 1] = pen.attr
        }
    }

    private fun glyphFor(cp: Int): Int {
        val graphics = if (siG1) lineG1 else lineG0
        if (!graphics || cp >= 0x80) return cp
        return when (cp.toChar()) {
            'j' -> 0x2518; 'k' -> 0x2510; 'l' -> 0x250C; 'm' -> 0x2514
            'n' -> 0x253C; 'q' -> 0x2500; 'x' -> 0x2502; 't' -> 0x251C
            'u' -> 0x2524; 'w' -> 0x2534; 'v' -> 0x252C; 'a' -> 0x00B1
            'f' -> 0x00B0; '0' -> 0x0023; 'g' -> 0x2592; 'h' -> 0x2593
            'i' -> 0x2588; '~' -> 0x00B7; '^' -> 0x2191
            else -> cp
        }
    }

    private fun widthOf(cp: Int): Int {
        return when {
            cp in 0x0300..0x036F || cp in 0x0483..0x0489 || cp in 0x1AB0..0x1BFF ||
                cp in 0x20D0..0x20FF || cp in 0xFE00..0xFE0F || cp in 0xFE20..0xFE2F ||
                cp in 0x1DC0..0x1DFF -> 0
            cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF ||
                cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xA000..0xA4CF ||
                cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF || cp in 0xFE30..0xFE4F ||
                cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 || cp in 0x20000..0x3FFFD -> 2
            else -> 1
        }
    }

    private fun control(cp: Int) {
        when (cp) {
            0x07 -> listener?.onBell()
            0x08 -> { if (wrapPending) wrapPending = false else if (cursorCol > 0) cursorCol-- }
            0x09 -> { cursorCol = nextTabCol(); wrapPending = false }
            0x0a, 0x0b, 0x0c -> lineFeed()
            0x0d -> { cursorCol = 0; wrapPending = false }
            0x0e -> siG1 = true
            0x0f -> siG1 = false
            else -> {}
        }
    }

    private fun nextTabCol(): Int {
        val ts = tabStops
        if (ts != null) {
            var c = cursorCol + 1
            while (c < cols) { if (ts[c]) return c; c++ }
            return cols - 1
        }
        val next = cursorCol - (cursorCol % 8) + 8
        return if (next < cols) next else cols - 1
    }

    private fun setTabStop() {
        val ts = tabStops ?: BooleanArray(cols).also { tabStops = it }
        ts[cursorCol.coerceAtMost(cols - 1)] = true
    }

    // ------------------------------------------------------------------ alt screen

    private fun enterAlt() {
        if (altActive) return
        savedRows = screenRows; savedBack = ArrayDeque(back)
        savedCols = cols; savedTop = scrollTop; savedBottom = scrollBottom
        savedRow = cursorRow; savedCol = cursorCol; savedPen.copyFrom(pen)
        altActive = true
        screenRows = Array(rows) { LineData(cols) }
        back.clear()
        scrollTop = 0; scrollBottom = rows - 1
        pen = Pen()
        moveTo(0, 0)
    }

    private fun exitAlt() {
        if (!altActive) return
        altActive = false
        var rowsToRestore = savedRows ?: Array(rows) { LineData(cols) }
        var backToRestore = savedBack ?: ArrayDeque()
        var sr = savedRow; var sc = savedCol
        if (savedCols != cols) {
            val origBackSize = savedBack?.size ?: 0
            val virt = ArrayList<LineData>(); virt.addAll(savedBack!!); virt.addAll(rowsToRestore)
            val all = rechunkAll(virt, savedCols, cols)
            val newBackSize = maxOf(0, all.size - rows)
            backToRestore = ArrayDeque(all.subList(0, newBackSize))
            val flat = (origBackSize + sr) * savedCols + sc
            val vrow = (flat / cols).coerceIn(0, all.size - 1)
            sr = (vrow - newBackSize).coerceIn(0, rows - 1)
            sc = (flat % cols).coerceIn(0, cols - 1)
            rowsToRestore = buildScreen(all, newBackSize)
        }
        screenRows = rowsToRestore
        back.clear(); back.addAll(backToRestore)
        scrollTop = 0; scrollBottom = rows - 1
        pen.copyFrom(savedPen)
        moveTo(sr, sc)
    }

    // ------------------------------------------------------------------ resize

    fun setMaxScrollback(n: Int) {
        synchronized(this) {
            maxScrollback = n.coerceAtLeast(1)
            while (back.size > maxScrollback) back.removeFirst()
        }
    }

    fun resize(newCols: Int, newRows: Int) {
        synchronized(this) {
            if (newCols == cols && newRows == rows) return
            val vcur = if (altActive) cursorRow * cols + cursorCol
            else (back.size + cursorRow) * cols + cursorCol
            val input: List<LineData> =
                if (altActive) screenRows.toList() else back.toList() + screenRows.toList()
            val all = rechunkAll(input, cols, newCols)
            cols = newCols; rows = newRows
            if (altActive) {
                back.clear()
                screenRows = buildScreen(all, 0)
                val vrow = (vcur / newCols).coerceIn(0, maxOf(0, all.size - 1))
                moveTo(vrow.coerceIn(0, rows - 1), vcur % newCols)
            } else {
                val newBackSize = maxOf(0, all.size - rows)
                val capped = minOf(newBackSize, maxScrollback)
                val backStart = newBackSize - capped
                back.clear(); back.addAll(all.subList(backStart, newBackSize))
                screenRows = buildScreen(all, newBackSize)
                val vrow = (vcur / newCols).coerceIn(0, maxOf(0, all.size - 1))
                moveTo((vrow - newBackSize).coerceIn(0, rows - 1), vcur % newCols)
            }
            scrollTop = 0; scrollBottom = rows - 1
            wrapPending = false; tabStops = null
        }
    }

    private fun buildScreen(all: List<LineData>, from: Int): Array<LineData> =
        Array(rows) { i -> val idx = from + i; if (idx < all.size) all[idx] else LineData(cols) }

    private fun rechunkAll(lines: List<LineData>, oldCols: Int, newCols: Int): List<LineData> {
        if (newCols == oldCols) return ArrayList(lines)
        val out = ArrayList<LineData>(lines.size + rows)
        val piecesC = ArrayList<IntArray>()
        val piecesF = ArrayList<IntArray>()
        val piecesB = ArrayList<IntArray>()
        val piecesA = ArrayList<IntArray>()
        var pendingLen = 0
        for (line in lines) {
            piecesC.add(line.codes); piecesF.add(line.fg)
            piecesB.add(line.bg); piecesA.add(line.attr)
            pendingLen += line.cols
            if (!line.wrapped) {
                emitLogical(out, piecesC, piecesF, piecesB, piecesA, pendingLen, newCols)
                piecesC.clear(); piecesF.clear(); piecesB.clear(); piecesA.clear()
                pendingLen = 0
            }
        }
        if (pendingLen > 0) {
            emitLogical(out, piecesC, piecesF, piecesB, piecesA, pendingLen, newCols)
        }
        return out
    }

    private fun emitLogical(
        out: MutableList<LineData>,
        piecesC: List<IntArray>, piecesF: List<IntArray>,
        piecesB: List<IntArray>, piecesA: List<IntArray>, totalLen: Int, newCols: Int
    ) {
        val flatC = IntArray(totalLen); val flatF = IntArray(totalLen)
        val flatB = IntArray(totalLen); val flatA = IntArray(totalLen)
        var off = 0
        for (idx in piecesC.indices) {
            System.arraycopy(piecesC[idx], 0, flatC, off, piecesC[idx].size)
            System.arraycopy(piecesF[idx], 0, flatF, off, piecesF[idx].size)
            System.arraycopy(piecesB[idx], 0, flatB, off, piecesB[idx].size)
            System.arraycopy(piecesA[idx], 0, flatA, off, piecesA[idx].size)
            off += piecesC[idx].size
        }
        var pos = 0
        while (pos < totalLen) {
            val len = minOf(newCols, totalLen - pos)
            val ld = LineData(newCols)
            System.arraycopy(flatC, pos, ld.codes, 0, len)
            System.arraycopy(flatF, pos, ld.fg, 0, len)
            System.arraycopy(flatB, pos, ld.bg, 0, len)
            System.arraycopy(flatA, pos, ld.attr, 0, len)
            ld.wrapped = pos + len < totalLen
            out.add(ld)
            pos += len
        }
        if (out.isEmpty() || totalLen == 0) out.add(LineData(newCols))
    }

    fun resetHard() {
        screenRows = Array(rows) { LineData(cols) }
        back.clear()
        pen = Pen()
        scrollTop = 0; scrollBottom = rows - 1
        wrapPending = false
        cursorVisible = true; autoWrap = true; appCursorKeys = false
        bracketedPaste = false; originMode = false; screenReverse = false
        siG1 = false; lineG0 = false; lineG1 = false; tabStops = null
        fgOverride = null; bgOverride = null; paletteOverride.fill(-1)
        lastPrinted = -1
        params.clear(); osc.setLength(0); state = S_GROUND
        moveTo(0, 0)
    }

    // ------------------------------------------------------------------ accessors

    fun lineAt(virtual: Int): LineData? = when {
        virtual < back.size -> back[virtual]
        virtual - back.size < rows -> screenRows[virtual - back.size]
        else -> null
    }

    fun copyVisibleText(): String = synchronized(this) {
        val sb = StringBuilder()
        for (r in 0 until rows) {
            val line = screenRows[r]
            var end = cols
            while (end > 0 && line.codes[end - 1] == SPACE) end--
            for (i in 0 until end) sb.appendCodePoint(line.codes[i])
            sb.append('\n')
        }
        sb.toString()
    }

    // ------------------------------------------------------------------ OSC

    private fun finishOsc() {
        val s = osc.toString()
        val semi = s.indexOf(';')
        val code = if (semi < 0) s else s.substring(0, semi)
        val arg = if (semi < 0) "" else s.substring(semi + 1)
        when (code) {
            "0", "2" -> {
                windowTitle = arg
                listener?.onTitle(arg)
            }
            "10" -> parseColor(arg)?.let { fgOverride = it }
            "11" -> parseColor(arg)?.let { bgOverride = it }
            "4" -> {
                val rest = arg.split(':', limit = 2).let {
                    if (it.size == 2 && it[1].startsWith(";")) listOf(it[0], it[1].substring(1))
                    else arg.split(';', limit = 2)
                }
                if (rest.size == 2) {
                    val idx = rest[0].toIntOrNull() ?: -1
                    val col = parseColor(rest[1])
                    if (idx in 0..255 && col != null) paletteOverride[idx] = col
                }
            }
            "52" -> {
                val b64 = arg.split(';').lastOrNull()
                if (!b64.isNullOrEmpty() && b64 != "-") {
                    runCatching {
                        val dec = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
                        listener?.onClipboard(String(dec, Charsets.UTF_8))
                    }
                }
            }
            else -> {}
        }
        osc.setLength(0)
    }

    private fun parseColor(sRaw: String): Int? {
        val s = sRaw.trim().lowercase(Locale.ROOT)
        if (s.isEmpty()) return null
        if (s.startsWith("#") && (s.length == 7 || s.length == 4)) {
            val h = s.substring(1)
            val full = if (h.length == 3) h.map { "$it$it" }.joinToString("") else h
            return runCatching {
                (0xFF000000.toInt() or (full.toInt(16) and 0xFFFFFF))
            }.getOrNull()
        }
        if (s.startsWith("rgb:")) {
            val parts = s.substring(4).split('/')
            if (parts.size == 3) {
                val r = parts[0].toIntOrNull(16); val g = parts[1].toIntOrNull(16); val b = parts[2].toIntOrNull(16)
                if (r != null && g != null && b != null)
                    return 0xFF000000.toInt() or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
            }
        }
        return null
    }
}
