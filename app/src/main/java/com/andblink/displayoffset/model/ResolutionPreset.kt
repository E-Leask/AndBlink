package com.andblink.displayoffset.model

/**
 * Curated virtual desktop resolution & DPI presets designed to map 1:1 natively
 * inside a 1920×1080 external display / display glasses viewport across 16:9, 16:10,
 * 4:3, and 5:4 aspect ratios.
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

    companion object {
        val DEFAULT_PRESETS: List<ResolutionPreset> = listOf(
            // 16:9
            ResolutionPreset(1920, 1080, 200, "16:9"),
            ResolutionPreset(1920, 1080, 160, "16:9", "Desktop Dense"),
            ResolutionPreset(1600, 900, 180, "16:9"),
            ResolutionPreset(1280, 720, 160, "16:9"),

            // 16:10
            ResolutionPreset(1728, 1080, 200, "16:10", "Full Height"),
            ResolutionPreset(1728, 1080, 160, "16:10", "Desktop Dense"),
            ResolutionPreset(1680, 1050, 190, "16:10"),
            ResolutionPreset(1440, 900, 180, "16:10"),
            ResolutionPreset(1280, 800, 160, "16:10"),

            // 4:3
            ResolutionPreset(1440, 1080, 200, "4:3", "Full Height"),
            ResolutionPreset(1440, 1080, 160, "4:3", "Desktop Dense"),
            ResolutionPreset(1280, 960, 180, "4:3"),
            ResolutionPreset(1024, 768, 160, "4:3"),

            // 5:4
            ResolutionPreset(1350, 1080, 200, "5:4", "Full Height"),
            ResolutionPreset(1350, 1080, 160, "5:4", "Desktop Dense"),
            ResolutionPreset(1280, 1024, 190, "5:4"),
            ResolutionPreset(960, 768, 160, "5:4")
        )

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
