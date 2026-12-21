package com.andblink.displayoffset.model

import java.util.Locale
import kotlin.math.abs

/**
 * Curated virtual desktop resolution & DPI presets designed to map 1:1 natively
 * inside a 1920×1080 external display / display glasses viewport across 16:9, 16:10,
 * 3:2, 4:3, and 5:4 aspect ratios.
 */
data class ResolutionPreset(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val aspectRatio: String,
    val note: String? = null
) {
    val label: String
        get() = if (note.isNullOrBlank()) {
            "$width × $height ($aspectRatio, $dpi dpi)"
        } else {
            "$width × $height ($aspectRatio, $dpi dpi — $note)"
        }

    val compactLabel: String
        get() = "${width}×${height} ($aspectRatio)"

    companion object {
        const val MIN_WIDTH = 640
        const val MAX_WIDTH = 3840
        const val MIN_HEIGHT = 480
        const val MAX_HEIGHT = 2160
        const val MIN_DPI = 120
        const val MAX_DPI = 480

        /**
         * 1-tap full-1080p-height presets shown as quick ratio chips in Card 2.
         * All map 1:1 natively onto a 1920×1080 external display with zero vertical scaling.
         */
        val FULL_HEIGHT_RATIO_PRESETS: List<ResolutionPreset> = listOf(
            ResolutionPreset(1920, 1080, 200, "16:9"),
            ResolutionPreset(1728, 1080, 200, "16:10", "Full Height"),
            ResolutionPreset(1620, 1080, 200, "3:2", "Full Height"),
            ResolutionPreset(1440, 1080, 200, "4:3", "Full Height"),
            ResolutionPreset(1350, 1080, 200, "5:4", "Full Height")
        )

        /**
         * Smaller standard presets offered inside the "More / Custom…" dialog.
         */
        val COMPACT_PRESETS: List<ResolutionPreset> = listOf(
            ResolutionPreset(1600, 900, 180, "16:9"),
            ResolutionPreset(1280, 720, 160, "16:9"),
            ResolutionPreset(1680, 1050, 190, "16:10"),
            ResolutionPreset(1440, 900, 180, "16:10"),
            ResolutionPreset(1280, 800, 160, "16:10"),
            ResolutionPreset(1440, 960, 180, "3:2"),
            ResolutionPreset(1200, 800, 160, "3:2"),
            ResolutionPreset(1280, 960, 180, "4:3"),
            ResolutionPreset(1024, 768, 160, "4:3"),
            ResolutionPreset(1280, 1024, 190, "5:4"),
            ResolutionPreset(960, 768, 160, "5:4")
        )

        val DEFAULT_PRESETS: List<ResolutionPreset> =
            FULL_HEIGHT_RATIO_PRESETS + COMPACT_PRESETS

        private val KNOWN_RATIOS: List<Pair<String, Double>> = listOf(
            "16:9" to (16.0 / 9.0),
            "16:10" to (16.0 / 10.0),
            "3:2" to (3.0 / 2.0),
            "4:3" to (4.0 / 3.0),
            "5:4" to (5.0 / 4.0)
        )

        fun formatAspectRatio(width: Int, height: Int): String {
            if (width <= 0 || height <= 0) return "—"
            val ratio = width.toDouble() / height.toDouble()
            for ((name, target) in KNOWN_RATIOS) {
                if (abs(ratio - target) <= 0.005) {
                    return name
                }
            }
            return String.format(Locale.US, "%.2f:1", ratio)
        }

        fun formatSummary(width: Int, height: Int, dpi: Int): String {
            val ratio = formatAspectRatio(width, height)
            return "$width × $height • $ratio • $dpi dpi"
        }

        fun normalizeEvenDimension(value: Int, min: Int, max: Int): Int {
            val clamped = value.coerceIn(min, max)
            return if (clamped % 2 == 0) clamped else (clamped - 1).coerceAtLeast(min)
        }

        fun findMatchingIndex(width: Int, height: Int, dpi: Int): Int {
            val exact = DEFAULT_PRESETS.indexOfFirst {
                it.width == width && it.height == height && it.dpi == dpi
            }
            if (exact >= 0) return exact
            val sameSize = DEFAULT_PRESETS.indexOfFirst {
                it.width == width && it.height == height
            }
            return if (sameSize >= 0) sameSize else 0
        }
    }
}
