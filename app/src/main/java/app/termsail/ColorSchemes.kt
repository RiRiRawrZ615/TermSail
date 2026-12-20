package app.termsail

object ColorSchemes {
    class Scheme(val id: String, val display: String, val palette: IntArray,
                 val defaultFg: Int, val defaultBg: Int)

    private fun build16(base: IntArray): IntArray {
        val p = IntArray(256)
        for (i in 0 until 16) p[i] = base[i]
        val steps = intArrayOf(0, 95, 135, 175, 215, 238)
        for (r in 0 until 6) for (g in 0 until 6) for (b in 0 until 6) {
            p[16 + 36 * r + 6 * g + b] =
                (0xFF000000.toInt() or (steps[r] shl 16) or (steps[g] shl 8) or steps[b])
        }
        for (i in 0 until 24) {
            val gr = 8 + i * 10
            p[232 + i] = 0xFF000000.toInt() or (gr shl 16) or (gr shl 8) or gr
        }
        return p
    }

    // 0 black, 1 red, 2 green, 3 yellow, 4 blue, 5 magenta, 6 cyan, 7 white,
    // 8 bright black ... 15 bright white
    private val DARK16 = intArrayOf(
        0xFF3C4350.toInt(), 0xFFD75F5F.toInt(), 0xFF4EB36A.toInt(), 0xFFD7A55F.toInt(),
        0xFF5F8AD7.toInt(), 0xFFB16AB3.toInt(), 0xFF56B3B3.toInt(), 0xFFFFFFFF.toInt(),
        0xFF6B7484.toInt(), 0xFFE57373.toInt(), 0xFF6FCF8B.toInt(), 0xFFE5C365.toInt(),
        0xFF73A2E5.toInt(), 0xFFC58AE5.toInt(), 0xFF6BCFD7.toInt(), 0xFFFFFFFF.toInt()
    )
    private val LIGHT16 = intArrayOf(
        0xFF1B1E2B.toInt(), 0xFFB02F2F.toInt(), 0xFF1E7A3A.toInt(), 0xFF8A6414.toInt(),
        0xFF1F4E9C.toInt(), 0xFF7A2F8A.toInt(), 0xFF1F7A7A.toInt(), 0xFF333A48.toInt(),
        0xFF6B7484.toInt(), 0xFFD74545.toInt(), 0xFF2FA050.toInt(), 0xFFC08A1F.toInt(),
        0xFF3A6FCF.toInt(), 0xFFA050B3.toInt(), 0xFF2FA0A0.toInt(), 0xFF0C0E15.toInt()
    )
    private val DRAC16 = intArrayOf(
        0xFF282A36.toInt(), 0xFFFF5555.toInt(), 0xFF50FA7B.toInt(), 0xFFF1FA8C.toInt(),
        0xFFBD93F9.toInt(), 0xFFFF79C6.toInt(), 0xFF8BE9FD.toInt(), 0xFFF8F8F2.toInt(),
        0xFF6272A4.toInt(), 0xFFFF6E6E.toInt(), 0xFF69FF94.toInt(), 0xFFFFE599.toInt(),
        0xFFD6ACFF.toInt(), 0xFFFF92DF.toInt(), 0xFFA4FFFF.toInt(), 0xFFFFFFFF.toInt()
    )

    val SCHEMES = listOf(
        Scheme("dark", "TermSail Dark", build16(DARK16), 0xFFFFFFFF.toInt(), 0xFF12141C.toInt()),
        Scheme("light", "Paper Light", build16(LIGHT16), 0xFF232734.toInt(), 0xFFF2F3F8.toInt()),
        Scheme("dracula", "Dracula", build16(DRAC16), 0xFFF8F8F2.toInt(), 0xFF282A36.toInt())
    )

    fun forName(id: String): Scheme = SCHEMES.firstOrNull { it.id == id } ?: SCHEMES[0]
}
