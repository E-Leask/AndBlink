package com.andblink.displayoffset.state

import android.content.Context
import android.content.SharedPreferences
import com.andblink.displayoffset.input.InputCoordinateMapper
import com.andblink.displayoffset.model.OffsetPreset
import com.andblink.displayoffset.model.OffsetState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

/**
 * Process-wide reactive store for display offset, virtual desktop parameters, and presets.
 * Safe to read from the OpenGL render thread and update from UI / input / controller threads.
 */
class OffsetStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<OffsetState> = _state.asStateFlow()

    val current: OffsetState
        get() = _state.value

    private fun loadInitialState(): OffsetState {
        val defaults = OffsetState.defaultPresets()
        val presets = defaults.map { def ->
            OffsetPreset(
                slot = def.slot,
                label = prefs.getString("preset_${def.slot}_label", def.label) ?: def.label,
                offsetX = prefs.getFloat("preset_${def.slot}_x", def.offsetX),
                offsetY = prefs.getFloat("preset_${def.slot}_y", def.offsetY),
                scale = prefs.getFloat("preset_${def.slot}_scale", def.scale)
            )
        }
        val virtualWidth = prefs.getInt(KEY_VIRTUAL_WIDTH, 1920)
        val virtualHeight = prefs.getInt(KEY_VIRTUAL_HEIGHT, 1080)
        val scale = prefs.getFloat(KEY_SCALE, 1.0f).coerceIn(OffsetState.MIN_SCALE, OffsetState.MAX_SCALE)
        val rawOffsetX = prefs.getFloat(KEY_OFFSET_X, 0f)
        val rawOffsetY = prefs.getFloat(KEY_OFFSET_Y, 0f)

        val validOffsets = rawOffsetX.isFinite() && rawOffsetY.isFinite()
        val rect = if (validOffsets) {
            InputCoordinateMapper.computeDisplayRect(
                viewportWidth = virtualWidth,
                viewportHeight = virtualHeight,
                virtualWidth = virtualWidth,
                virtualHeight = virtualHeight,
                offsetX = rawOffsetX,
                offsetY = rawOffsetY,
                scale = scale,
                fitToViewport = false
            )
        } else {
            null
        }
        val visibleFraction = rect?.let {
            InputCoordinateMapper.visibleFraction(it, virtualWidth, virtualHeight)
        } ?: 0f

        // Never start cold with the desktop pushed completely off-screen into black
        val safeOffsetX: Float
        val safeOffsetY: Float
        if (visibleFraction < MIN_STARTUP_VISIBLE_FRACTION) {
            safeOffsetX = 0f
            safeOffsetY = 0f
            if (rawOffsetX != 0f || rawOffsetY != 0f) {
                prefs.edit()
                    .putFloat(KEY_OFFSET_X, 0f)
                    .putFloat(KEY_OFFSET_Y, 0f)
                    .apply()
            }
        } else {
            safeOffsetX = rawOffsetX
            safeOffsetY = rawOffsetY
        }

        return OffsetState(
            offsetX = safeOffsetX,
            offsetY = safeOffsetY,
            scale = scale,
            stepPx = prefs.getFloat(KEY_STEP_PX, 24f),
            coarseStepPx = prefs.getFloat(KEY_COARSE_STEP_PX, 96f),
            stickSpeedPxPerSec = prefs.getFloat(KEY_STICK_SPEED, 720f),
            showGuides = prefs.getBoolean(KEY_SHOW_GUIDES, true),
            virtualWidth = virtualWidth,
            virtualHeight = virtualHeight,
            virtualDpi = prefs.getInt(KEY_VIRTUAL_DPI, 200),
            showSystemDecorations = prefs.getBoolean(KEY_SHOW_DECORATIONS, true),
            presets = presets
        )
    }

    /**
     * Checks whether the current offset places the virtual desktop off-screen inside the given
     * output viewport; if less than [MIN_STARTUP_VISIBLE_FRACTION] is visible, resets to `(0, 0)`
     * and returns true so the UI can inform the user.
     */
    fun ensureVisibleForViewport(
        viewportWidth: Int,
        viewportHeight: Int,
        fitToViewport: Boolean
    ): Boolean {
        val s = _state.value
        val rect = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            virtualWidth = s.virtualWidth,
            virtualHeight = s.virtualHeight,
            offsetX = s.offsetX,
            offsetY = s.offsetY,
            scale = s.scale,
            fitToViewport = fitToViewport
        )
        if (InputCoordinateMapper.visibleFraction(rect, viewportWidth, viewportHeight) < MIN_STARTUP_VISIBLE_FRACTION) {
            resetOffset()
            return true
        }
        return false
    }

    fun nudge(dx: Float, dy: Float) {
        _state.update { s ->
            val maxX = s.virtualWidth * 1.25f
            val maxY = s.virtualHeight * 1.25f
            val nextX = (s.offsetX + dx).coerceIn(-maxX, maxX)
            val nextY = (s.offsetY + dy).coerceIn(-maxY, maxY)
            s.copy(offsetX = nextX, offsetY = nextY)
        }
        persistOffset()
    }

    fun setOffset(x: Float, y: Float) {
        _state.update { s ->
            val maxX = s.virtualWidth * 1.25f
            val maxY = s.virtualHeight * 1.25f
            s.copy(
                offsetX = x.coerceIn(-maxX, maxX),
                offsetY = y.coerceIn(-maxY, maxY)
            )
        }
        persistOffset()
    }

    fun resetOffset() {
        _state.update { it.copy(offsetX = 0f, offsetY = 0f, scale = 1.0f) }
        persistOffset()
    }

    fun adjustScale(delta: Float) {
        _state.update { s ->
            val next = ((s.scale + delta) * 100f).roundToInt() / 100f
            s.copy(scale = next.coerceIn(OffsetState.MIN_SCALE, OffsetState.MAX_SCALE))
        }
        persistOffset()
    }

    fun setScale(scale: Float) {
        _state.update { s ->
            s.copy(scale = scale.coerceIn(OffsetState.MIN_SCALE, OffsetState.MAX_SCALE))
        }
        persistOffset()
    }

    fun toggleGuides(): Boolean {
        var newValue = false
        _state.update { s ->
            newValue = !s.showGuides
            s.copy(showGuides = newValue)
        }
        prefs.edit().putBoolean(KEY_SHOW_GUIDES, newValue).apply()
        return newValue
    }

    fun toggleOffsetLock(): Boolean {
        var newValue = false
        _state.update { s ->
            newValue = !s.offsetLockMode
            s.copy(offsetLockMode = newValue)
        }
        return newValue
    }

    fun setOffsetLock(enabled: Boolean) {
        _state.update { it.copy(offsetLockMode = enabled) }
    }

    fun recallPreset(slot: Int): OffsetPreset? {
        val preset = _state.value.presets.firstOrNull { it.slot == slot } ?: return null
        _state.update { s ->
            s.copy(
                offsetX = preset.offsetX,
                offsetY = preset.offsetY,
                scale = preset.scale.coerceIn(OffsetState.MIN_SCALE, OffsetState.MAX_SCALE)
            )
        }
        persistOffset()
        return preset
    }

    fun savePreset(slot: Int): OffsetPreset? {
        val cur = _state.value
        val existing = cur.presets.firstOrNull { it.slot == slot } ?: return null
        val updated = existing.copy(
            offsetX = cur.offsetX,
            offsetY = cur.offsetY,
            scale = cur.scale
        )
        _state.update { s ->
            s.copy(presets = s.presets.map { if (it.slot == slot) updated else it })
        }
        prefs.edit()
            .putFloat("preset_${slot}_x", updated.offsetX)
            .putFloat("preset_${slot}_y", updated.offsetY)
            .putFloat("preset_${slot}_scale", updated.scale)
            .apply()
        return updated
    }

    fun setVirtualDisplayConfig(
        width: Int,
        height: Int,
        dpi: Int,
        showSystemDecorations: Boolean
    ) {
        _state.update {
            it.copy(
                virtualWidth = width.coerceIn(640, 3840),
                virtualHeight = height.coerceIn(480, 2160),
                virtualDpi = dpi.coerceIn(120, 480),
                showSystemDecorations = showSystemDecorations
            )
        }
        prefs.edit()
            .putInt(KEY_VIRTUAL_WIDTH, _state.value.virtualWidth)
            .putInt(KEY_VIRTUAL_HEIGHT, _state.value.virtualHeight)
            .putInt(KEY_VIRTUAL_DPI, _state.value.virtualDpi)
            .putBoolean(KEY_SHOW_DECORATIONS, showSystemDecorations)
            .apply()
    }

    fun setStepSizes(stepPx: Float, coarseStepPx: Float, stickSpeedPxPerSec: Float) {
        _state.update {
            it.copy(
                stepPx = stepPx.coerceIn(1f, 200f),
                coarseStepPx = coarseStepPx.coerceIn(4f, 400f),
                stickSpeedPxPerSec = stickSpeedPxPerSec.coerceIn(100f, 2400f)
            )
        }
        prefs.edit()
            .putFloat(KEY_STEP_PX, _state.value.stepPx)
            .putFloat(KEY_COARSE_STEP_PX, _state.value.coarseStepPx)
            .putFloat(KEY_STICK_SPEED, _state.value.stickSpeedPxPerSec)
            .apply()
    }

    fun setActiveSession(virtualDisplayId: Int, targetGlassesDisplayId: Int) {
        _state.update {
            it.copy(
                activeVirtualDisplayId = virtualDisplayId,
                targetGlassesDisplayId = targetGlassesDisplayId
            )
        }
    }

    fun setFloatingWidgetVisible(visible: Boolean) {
        _state.update { it.copy(floatingWidgetVisible = visible) }
    }

    fun getFloatingWidgetPosition(defaultX: Int, defaultY: Int): Pair<Int, Int> {
        val x = prefs.getInt(KEY_FLOATING_WIDGET_X, defaultX)
        val y = prefs.getInt(KEY_FLOATING_WIDGET_Y, defaultY)
        return x to y
    }

    fun setFloatingWidgetPosition(x: Int, y: Int) {
        prefs.edit()
            .putInt(KEY_FLOATING_WIDGET_X, x)
            .putInt(KEY_FLOATING_WIDGET_Y, y)
            .apply()
    }

    private fun persistOffset() {
        val cur = _state.value
        prefs.edit()
            .putFloat(KEY_OFFSET_X, cur.offsetX)
            .putFloat(KEY_OFFSET_Y, cur.offsetY)
            .putFloat(KEY_SCALE, cur.scale)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "andblink_offset_prefs"
        private const val KEY_OFFSET_X = "offset_x"
        private const val KEY_OFFSET_Y = "offset_y"
        private const val KEY_SCALE = "scale"
        private const val KEY_STEP_PX = "step_px"
        private const val KEY_COARSE_STEP_PX = "coarse_step_px"
        private const val KEY_STICK_SPEED = "stick_speed"
        private const val KEY_SHOW_GUIDES = "show_guides"
        private const val KEY_VIRTUAL_WIDTH = "virtual_width"
        private const val KEY_VIRTUAL_HEIGHT = "virtual_height"
        private const val KEY_VIRTUAL_DPI = "virtual_dpi"
        private const val KEY_SHOW_DECORATIONS = "show_decorations"
        private const val KEY_FLOATING_WIDGET_X = "floating_widget_x"
        private const val KEY_FLOATING_WIDGET_Y = "floating_widget_y"
        private const val MIN_STARTUP_VISIBLE_FRACTION = 0.10f
    }
}

