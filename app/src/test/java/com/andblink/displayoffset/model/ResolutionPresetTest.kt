package com.andblink.displayoffset.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolutionPresetTest {

    @Test
    fun allDefaultPresets_fitWithin1080p_andMatchDeclaredAspectRatio() {
        val presets = ResolutionPreset.DEFAULT_PRESETS
        assertTrue(presets.isNotEmpty())

        val expectedRatios = mapOf(
            "16:9" to 16.0 / 9.0,
            "16:10" to 16.0 / 10.0,
            "3:2" to 3.0 / 2.0,
            "4:3" to 4.0 / 3.0,
            "5:4" to 5.0 / 4.0
        )

        for (preset in presets) {
            assertTrue("${preset.label} width should fit within 1920", preset.width in 640..1920)
            assertTrue("${preset.label} height should fit within 1080", preset.height in 480..1080)
            assertTrue("${preset.label} dpi should be within 120..480", preset.dpi in 120..480)
            assertEquals("${preset.label} width should be even", 0, preset.width % 2)
            assertEquals("${preset.label} height should be even", 0, preset.height % 2)

            val expectedRatio = expectedRatios[preset.aspectRatio]
                ?: error("Unexpected aspect ratio ${preset.aspectRatio}")
            val actualRatio = preset.width.toDouble() / preset.height.toDouble()
            assertEquals(
                "${preset.label} should match ${preset.aspectRatio}",
                expectedRatio,
                actualRatio,
                0.0001
            )
        }
    }

    @Test
    fun fullHeightRatioPresets_coverAllFiveQuickRatiosAt1080p() {
        val ratios = ResolutionPreset.FULL_HEIGHT_RATIO_PRESETS.map { it.aspectRatio }
        assertEquals(listOf("16:9", "16:10", "3:2", "4:3", "5:4"), ratios)
        assertTrue(ResolutionPreset.FULL_HEIGHT_RATIO_PRESETS.all { it.height == 1080 })
    }

    @Test
    fun formatAspectRatio_recognizesKnownAndCustomRatios() {
        assertEquals("16:9", ResolutionPreset.formatAspectRatio(1920, 1080))
        assertEquals("16:10", ResolutionPreset.formatAspectRatio(1728, 1080))
        assertEquals("3:2", ResolutionPreset.formatAspectRatio(1620, 1080))
        assertEquals("4:3", ResolutionPreset.formatAspectRatio(1440, 1080))
        assertEquals("5:4", ResolutionPreset.formatAspectRatio(1350, 1080))
        assertEquals("1.48:1", ResolutionPreset.formatAspectRatio(1600, 1080))
    }

    @Test
    fun normalizeEvenDimension_clampsAndEnsuresEvenValues() {
        assertEquals(1620, ResolutionPreset.normalizeEvenDimension(1621, 640, 3840))
        assertEquals(640, ResolutionPreset.normalizeEvenDimension(300, 640, 3840))
        assertEquals(2160, ResolutionPreset.normalizeEvenDimension(5000, 480, 2160))
    }

    @Test
    fun findMatchingIndex_matchesExactSizeAndDpi_thenFallsBackToSizeOrDefault() {
        val idx3x2 = ResolutionPreset.findMatchingIndex(1620, 1080, 200)
        assertEquals(1620, ResolutionPreset.DEFAULT_PRESETS[idx3x2].width)
        assertEquals(1080, ResolutionPreset.DEFAULT_PRESETS[idx3x2].height)

        val idx5x4FallbackDpi = ResolutionPreset.findMatchingIndex(1280, 1024, 240)
        assertEquals(1280, ResolutionPreset.DEFAULT_PRESETS[idx5x4FallbackDpi].width)
        assertEquals(1024, ResolutionPreset.DEFAULT_PRESETS[idx5x4FallbackDpi].height)

        val idxUnknown = ResolutionPreset.findMatchingIndex(800, 600, 160)
        assertEquals(0, idxUnknown)
    }
}
