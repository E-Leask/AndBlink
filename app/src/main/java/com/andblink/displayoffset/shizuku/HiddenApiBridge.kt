package com.andblink.displayoffset.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.util.Log
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface

/**
 * Reflection bridge for AOSP hidden display and input APIs (Android 12–17) executed inside the
 * privileged Shizuku UserService process.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal object HiddenApiBridge {

    private const val TAG = "HiddenApiBridge"

    // Standard public DisplayManager flags
    const val VIRTUAL_DISPLAY_FLAG_PUBLIC = 1 shl 0
    const val VIRTUAL_DISPLAY_FLAG_PRESENTATION = 1 shl 1
    const val VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY = 1 shl 3

    // Hidden AOSP DisplayManager flags (consistent across Android 12–17)
    const val VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 shl 6
    const val VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT = 1 shl 7
    const val VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
    const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
    const val VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 11
    const val VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 shl 12
    const val VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = 1 shl 14
    const val VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP = 1 shl 15
    const val VIRTUAL_DISPLAY_FLAG_ALLOWS_CONTENT_MODE_SWITCH = 1 shl 17

    private const val API_37_ANDROID_17 = 37
    private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

    data class VirtualDisplayResult(
        val virtualDisplay: VirtualDisplay,
        val tierDescription: String,
        val appliedFlags: Int
    )

    /**
     * Creates a VirtualDisplay with progressive flag fallback so Android 15/16/17 devices with
     * stricter ADD_TRUSTED_DISPLAY policies degrade gracefully instead of crashing.
     */
    fun createPrivilegedVirtualDisplay(
        baseContext: Context,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        showSystemDecorations: Boolean
    ): VirtualDisplayResult {
        val shellContext = ShellContextWrapper(baseContext)
        val displayManager = obtainDisplayManager(shellContext)

        val decorFlag = if (showSystemDecorations) {
            VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS
        } else {
            0
        }

        val isAndroid17OrHigher = Build.VERSION.SDK_INT >= API_37_ANDROID_17 ||
            (Build.VERSION.SDK_INT == API_37_ANDROID_17 - 1 && Build.VERSION.PREVIEW_SDK_INT > 0)

        val tiers = buildList {
            // On Android 17+, full Desktop Mode ("desk" with minimize/maximize/close window headers)
            // requires VIRTUAL_DISPLAY_FLAG_ALLOWS_CONTENT_MODE_SWITCH. Android 17 ignores that flag
            // if SHOULD_SHOW_SYSTEM_DECORATIONS or OWN_CONTENT_ONLY is also set; the system manages
            // desktop system decorations automatically once content-mode switching is enabled.
            if (isAndroid17OrHigher && showSystemDecorations) {
                add(
                    "Tier 0 (Android 17+ Desktop Mode — Content Mode Switch)" to (
                        VIRTUAL_DISPLAY_FLAG_PUBLIC or
                            VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                            VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
                            VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT or
                            VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL or
                            VIRTUAL_DISPLAY_FLAG_ALLOWS_CONTENT_MODE_SWITCH or
                            VIRTUAL_DISPLAY_FLAG_TRUSTED or
                            VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP or
                            VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED or
                            VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED or
                            VIRTUAL_DISPLAY_FLAG_OWN_FOCUS or
                            VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP
                        )
                )
            }
            add(
                "Tier 1 (Trusted Desktop + Own Focus)" to (
                    VIRTUAL_DISPLAY_FLAG_PUBLIC or
                        VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                        VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
                        VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT or
                        VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL or
                        decorFlag or
                        VIRTUAL_DISPLAY_FLAG_TRUSTED or
                        VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP or
                        VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED or
                        VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED or
                        VIRTUAL_DISPLAY_FLAG_OWN_FOCUS
                    )
            )
            add(
                "Tier 2 (Trusted Desktop, Default Display Group)" to (
                    VIRTUAL_DISPLAY_FLAG_PUBLIC or
                        VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                        VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
                        VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT or
                        VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL or
                        decorFlag or
                        VIRTUAL_DISPLAY_FLAG_TRUSTED or
                        VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
                    )
            )
            add(
                "Tier 3 (System Decorations without Trusted Flag)" to (
                    VIRTUAL_DISPLAY_FLAG_PUBLIC or
                        VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                        VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                        VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
                        VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT or
                        VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL or
                        decorFlag
                    )
            )
            add(
                "Tier 4 (Minimal Public Presentation Fallback)" to (
                    VIRTUAL_DISPLAY_FLAG_PUBLIC or
                        VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                        VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    )
            )
        }

        var lastError: Throwable? = null
        for ((tierName, flags) in tiers) {
            try {
                val vd = invokeCreateVirtualDisplay(
                    displayManager = displayManager,
                    name = name,
                    width = width,
                    height = height,
                    dpi = dpi,
                    surface = surface,
                    flags = flags
                )
                if (vd != null) {
                    Log.i(TAG, "Created VirtualDisplay id=${vd.display?.displayId} using $tierName (flags=0x${flags.toString(16)})")
                    return VirtualDisplayResult(vd, tierName, flags)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "$tierName failed: ${t.cause?.message ?: t.message}")
                lastError = t.cause ?: t
            }
        }

        throw IllegalStateException(
            "All VirtualDisplay creation tiers failed: ${lastError?.message}",
            lastError
        )
    }

    private fun obtainDisplayManager(context: Context): DisplayManager {
        return try {
            val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            ctor.newInstance(context)
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayManager(Context) ctor unavailable, using getSystemService: ${t.message}")
            context.getSystemService(DisplayManager::class.java)
        }
    }

    private fun invokeCreateVirtualDisplay(
        displayManager: DisplayManager,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        // Android 14+ prefers VirtualDisplayConfig.Builder; try it first so hidden flags pass cleanly.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
                val builderCtor = builderClass.getConstructor(
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                val builder = builderCtor.newInstance(name, width, height, dpi)
                builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
                builderClass.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
                val config = builderClass.getMethod("build").invoke(builder)

                val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
                val createMethod = DisplayManager::class.java.getMethod(
                    "createVirtualDisplay",
                    configClass
                )
                return createMethod.invoke(displayManager, config) as? VirtualDisplay
            } catch (t: Throwable) {
                val root = t.cause ?: t
                if (root is SecurityException) throw root
                Log.d(TAG, "VirtualDisplayConfig overload fallback: ${root.message}")
            }
        }

        // Standard 6-arg overload (works across Android 12–17)
        return displayManager.createVirtualDisplay(name, width, height, dpi, surface, flags)
    }

    /**
     * Sets target displayId (and optional mouse actionButton) on a MotionEvent or KeyEvent and
     * injects it asynchronously via InputManagerGlobal (Android 14+) or InputManager (Android 12–13).
     */
    fun injectInputEvent(
        event: InputEvent,
        targetDisplayId: Int,
        actionButton: Int = 0
    ): Boolean {
        return try {
            setDisplayId(event, targetDisplayId)
            if (actionButton != 0 && event is MotionEvent) {
                setActionButton(event, actionButton)
            }
            val (instance, method) = resolveInputInjector()
            method.invoke(instance, event, INJECT_INPUT_EVENT_MODE_ASYNC) as? Boolean ?: false
        } catch (t: Throwable) {
            Log.e(TAG, "injectInputEvent failed for display=$targetDisplayId: ${t.cause?.message ?: t.message}")
            false
        }
    }

    @Volatile
    private var cachedSetDisplayIdMethod: java.lang.reflect.Method? = null

    @Volatile
    private var cachedSetActionButtonMethod: java.lang.reflect.Method? = null

    private fun setDisplayId(event: InputEvent, displayId: Int) {
        val method = cachedSetDisplayIdMethod ?: InputEvent::class.java.getMethod(
            "setDisplayId",
            Int::class.javaPrimitiveType
        ).also { cachedSetDisplayIdMethod = it }
        method.invoke(event, displayId)
    }

    private fun setActionButton(event: MotionEvent, actionButton: Int) {
        val method = cachedSetActionButtonMethod ?: MotionEvent::class.java.getMethod(
            "setActionButton",
            Int::class.javaPrimitiveType
        ).also { cachedSetActionButtonMethod = it }
        method.invoke(event, actionButton)
    }

    @Volatile
    private var cachedInjector: Pair<Any, java.lang.reflect.Method>? = null

    private fun resolveInputInjector(): Pair<Any, java.lang.reflect.Method> {
        cachedInjector?.let { return it }

        // Android 14+ moved injectInputEvent onto android.hardware.input.InputManagerGlobal
        val candidateClasses = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager"
        )
        var lastError: Throwable? = null
        for (className in candidateClasses) {
            try {
                val clazz = Class.forName(className)
                val getInstance = clazz.getMethod("getInstance")
                val instance = getInstance.invoke(null) ?: continue
                val injectMethod = clazz.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                val resolved = instance to injectMethod
                cachedInjector = resolved
                return resolved
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("Unable to resolve InputManager injector", lastError)
    }
}

