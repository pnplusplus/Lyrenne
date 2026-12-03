package com.lyrenne.desktop.gamemode

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import com.lyrenne.desktop.lyrics.LyricLine
import com.lyrenne.desktop.lyrics.Romanizer
import com.lyrenne.desktop.settings.ThemeMode
import com.lyrenne.desktop.ui.components.rememberRomanized
import com.lyrenne.desktop.ui.theme.LyrenneTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayRomanizationTest {

    @Test
    fun `cjk lines carry romanized readings below current and next`() {
        val lines = listOf(
            LyricLine(1_000L, "君の名は"),
            LyricLine(4_000L, "私は学校へ行きます"),
        )
        val romanized = Romanizer.romanize(lines.map { it.text })
        val view = overlayLyricLinesView(lines, positionMs = 1_500L, romanized = romanized)

        assertEquals("君の名は", view.currentText)
        assertEquals("kimi no na wa", view.currentRomanized)
        assertEquals("私は学校へ行きます", view.nextText)
        assertEquals("watashi wa gakkou e ikimasu", view.nextRomanized)
    }

    @Test
    fun `korean and chinese lines also carry romanized readings`() {
        val korean = listOf(LyricLine(0L, "사랑해요"), LyricLine(3_000L, "보고 싶어"))
        val koView = overlayLyricLinesView(korean, 500L, Romanizer.romanize(korean.map { it.text }))
        assertEquals("사랑해요", koView.currentText)
        assertEquals("saranghaeyo", koView.currentRomanized)
        assertEquals("보고 싶어", koView.nextText)
        assertEquals("bogo sipeo", koView.nextRomanized)

        val chinese = listOf(LyricLine(0L, "我爱你"), LyricLine(3_000L, "再见"))
        val zhView = overlayLyricLinesView(chinese, 500L, Romanizer.romanize(chinese.map { it.text }))
        assertEquals("我爱你", zhView.currentText)
        assertEquals("wǒ ài nǐ", zhView.currentRomanized)
        assertEquals("再见", zhView.nextText)
        assertNotNull(zhView.nextRomanized)
    }

    @Test
    fun `disabled romanization leaves current and next without readings`() {
        val lines = listOf(
            LyricLine(0L, "君の名は"),
            LyricLine(3_000L, "東京に行った"),
        )
        val view = overlayLyricLinesView(lines, positionMs = 1_000L, romanized = emptyMap())

        assertEquals("君の名は", view.currentText)
        assertNull(view.currentRomanized)
        assertEquals("東京に行った", view.nextText)
        assertNull(view.nextRomanized)
    }

    @Test
    fun `mixed latin and cjk lines only attach readings to non-latin lines`() {
        val lines = listOf(
            LyricLine(0L, "Hello there"),
            LyricLine(2_000L, "君の名は"),
        )
        val romanized = Romanizer.romanize(lines.map { it.text })
        val view = overlayLyricLinesView(lines, positionMs = 500L, romanized = romanized)

        assertEquals("Hello there", view.currentText)
        assertNull(view.currentRomanized)
        assertEquals("君の名は", view.nextText)
        assertEquals("kimi no na wa", view.nextRomanized)
    }

    @Test
    fun `before first line shows note symbol without romanization while next keeps its reading`() {
        val lines = listOf(
            LyricLine(2_000L, "君の名は"),
            LyricLine(5_000L, "東京に行った"),
        )
        val romanized = Romanizer.romanize(lines.map { it.text })
        val view = overlayLyricLinesView(lines, positionMs = 500L, romanized = romanized)

        assertEquals("♪", view.currentText)
        assertNull(view.currentRomanized)
        assertEquals("君の名は", view.nextText)
        assertEquals("kimi no na wa", view.nextRomanized)
    }

    @Test
    fun `compose integration computes and clears romanized overlay lines when toggled`() {
        val lines = listOf(
            LyricLine(0L, "사랑해요"),
            LyricLine(4_000L, "보고 싶어"),
        )
        var enabled by mutableStateOf(true)
        var observedView: OverlayLyricLinesView? = null
        val scene = ImageComposeScene(OVERLAY_BASE_WIDTH_DP, OVERLAY_BASE_HEIGHT_DP, Density(1f)) {
            LyrenneTheme(themeMode = ThemeMode.DARK) {
                val romanized = rememberRomanized(lines, enabled)
                val display = overlayLyricLinesView(lines, positionMs = 500L, romanized = romanized)
                observedView = display
                Column {
                    OverlayLyricsBody(display, smoothPositionMs = 500L, accent = Color(0xFFE9C489))
                }
            }
        }
        try {
            val start = System.nanoTime()
            for (i in 0 until 40) {
                scene.render(System.nanoTime() - start)
                if (observedView?.currentRomanized != null) break
                Thread.sleep(25)
            }
            assertEquals("saranghaeyo", observedView?.currentRomanized)
            assertEquals("bogo sipeo", observedView?.nextRomanized)
            assertTrue(scene.render(System.nanoTime() - start).width == OVERLAY_BASE_WIDTH_DP)

            enabled = false
            for (i in 0 until 20) {
                scene.render(System.nanoTime() - start)
                if (observedView?.currentRomanized == null) break
                Thread.sleep(15)
            }
            assertNull(observedView?.currentRomanized)
            assertNull(observedView?.nextRomanized)
        } finally {
            scene.close()
        }
    }
}
