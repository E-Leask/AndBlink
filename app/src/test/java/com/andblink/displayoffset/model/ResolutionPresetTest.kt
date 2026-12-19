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
    fun defaultPresets_includeAllRequestedAspectRatios() {
        val ratios = ResolutionPreset.DEFAULT_PRESETS.map { it.aspectRatio }.toSet()
        assertTrue(ratios.contains("16:9"))
        assertTrue(ratios.contains("16:10"))
        assertTrue(ratios.contains("4:3"))
        assertTrue(ratios.contains("5:4"))
    }

    @Test
    fun findMatchingIndex_matchesExactSizeAndDpi_thenFallsBackToSizeOrDefault() {
        val idx16x10 = ResolutionPreset.findMatchingIndex(1728, 1080, 160)
        assertEquals(1728, ResolutionPreset.DEFAULT_PRESETS[idx16x10].width)
        assertEquals(1080, ResolutionPreset.DEFAULT_PRESETS[idx16x10].height)
        assertEquals(160, ResolutionPreset.DEFAULT_PRESETS[idx16x10].dpi)

        val idx5x4FallbackDpi = ResolutionPreset.findMatchingIndex(1280, 1024, 240)
        assertEquals(1280, ResolutionPreset.DEFAULT_PRESETS[idx5x4FallbackDpi].width)
        assertEquals(1024, ResolutionPreset.DEFAULT_PRESETS[idx5x4FallbackDpi].height)

        val idxUnknown = ResolutionPreset.findMatchingIndex(800, 600, 160)
        assertEquals(0, idxUnknown)
    }
}
