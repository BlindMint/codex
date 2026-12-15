package us.blindmint.codex.ui.main

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedReadingColorSerializationTest {

    @Test
    fun argbColorRoundTrip_preservesAllChannels() {
        val colors = listOf(
            Color(0xFFFF0000),
            Color(0xFF00FF00),
            Color(0xFF0000FF),
            Color(0xFF424242),
            Color(0x80123456),
            Color(0xFFFFFFFF),
            Color(0xFF000000)
        )

        for (color in colors) {
            val encodedLong = color.toArgb().toLong() and 0xFFFFFFFFL
            val hex = MainState.formatArgbHex(encodedLong)
            assertEquals(8, hex.length)

            val parsed = MainState.parseArgbHex(hex, fallback = 0xFFFF0000L)
            assertEquals(encodedLong, parsed)
            assertEquals(color.toArgb(), Color(parsed.toInt()).toArgb())
        }
    }

    @Test
    fun parseArgbHex_rejectsCorrupted64BitPackedColorStrings() {
        // Legacy bug wrote 16-hex-char 64-bit Color.value strings (e.g. "FFFF000000000000" or "0000FF0000000000")
        assertEquals(0xFFFF0000L, MainState.parseArgbHex("FFFF000000000000", fallback = 0xFFFF0000L))
        assertEquals(0xFF424242L, MainState.parseArgbHex("0000FF0000000000", fallback = 0xFF424242L))
        assertEquals(0xFFFF0000L, MainState.parseArgbHex("not-hex", fallback = 0xFFFF0000L))
    }

    @Test
    fun formatArgbHex_masksNegativeSignExtendedArgbLong() {
        val signExtendedRed = Color(0xFFFF0000).toArgb().toLong()
        assertEquals("FFFF0000", MainState.formatArgbHex(signExtendedRed))
    }
}
