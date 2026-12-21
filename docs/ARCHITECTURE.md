# AndBlink Architecture, Pipeline & Class Diagrams

This document describes the end-to-end video/input pipeline, foreground service hosting, class structure, and runtime interactions of **AndBlink**. All diagrams use standard GitHub-compatible [Mermaid](https://mermaid.js.org/) syntax.

Companion functional specification: [`docs/DESIGN_SPEC.md`](DESIGN_SPEC.md)

---

## 1. End-to-End Video, Offset & Input Pipeline

This diagram shows the live data flow in both directions: the **zero-copy GPU display pipeline** (top) that shifts Android Desktop Mode onto your Display Glasses over pure `#000000` black via a Foreground Service overlay host, and the **input & offset control pipeline** (bottom) that intercepts hotkeys/gamepads and remaps clicks back into the virtual desktop at 1:1 accuracy.

```mermaid
flowchart LR
    subgraph VIRT["1. Virtual Desktop Source (Display V)"]
        VD_APPS["Android Desktop Mode & Apps\n(VirtualDisplay V, Tier 1 Trusted\n16:9 / 16:10 / 3:2 / 4:3 / 5:4 Live Resize)"]
        SF["SurfaceFlinger &\nGPU BufferQueue"]
        VD_APPS --> SF
    end

    subgraph GL["2. Zero-Copy OpenGL ES Offset Compositor"]
        ST["SurfaceTexture\n(GL_TEXTURE_EXTERNAL_OES\nAuto-Resizes Buffer on Preset Change)"]
        RECT["InputCoordinateMapper\ncomputeDisplayRect(offsetX, offsetY, scale)"]
        RENDER["OffsetGLRenderer (GLES 2.0)\nShifted Quad over #000000 Black\n+ Optional Cyan/Amber Border"]
        SF ==>|"Zero-copy Surface\npassed via Binder IPC"| ST
        ST --> RENDER
        RECT --> RENDER
    end

    subgraph OUT["3. Output Surface & Physical Glasses"]
        FGS["GlassesSessionService\n(Foreground Service + Ongoing Notification)"]
        OUT_ACT["GlassesOutputActivity (Display G)\nShizuku --windowingMode 1 Fullscreen\nHides Display G Taskbar & StatusBar"]
        PREV["GlassesOutputActivity (Display 0)\nLocal Preview Mode (fitToViewport=true)"]
        DP["USB-C DP Alt Mode"]
        GLASSES["Micro-OLED Display Glasses\n#000000 Margin = Transparent / Off"]
        FGS -->|"Launches & Keeps Alive\nin Background"| OUT_ACT
        RENDER --> OUT_ACT
        RENDER -.->|"Preview Mode"| PREV
        OUT_ACT --> DP --> GLASSES
    end

    subgraph CTRL_PIPE["4. Offset Control Path (Dual-Focus + Phone Floating Pad)"]
        HID_CTRL["Keyboard Hotkeys (Ctrl+Alt+...)\n& Bluetooth Gamepad (L1+Stick/D-Pad)"]
        FLOAT_PAD["FloatingPresetOverlay (Display 0)\n5-Button Compass: 0,0 + NW/NE/SW/SE P1-P4"]
        OIC["OffsetInputController\nDeadzone + Quadratic Curve"]
        CHOREO["Choreographer VSync Ticker\n(Continuous Analog Panning)"]
        STORE["OffsetStore\nStateFlow + SharedPreferences"]
        HID_CTRL --> OIC --> STORE
        OIC --> CHOREO --> STORE
        FLOAT_PAD -->|"Recall / Save P1-P4\n& Reset (0,0)"| STORE
        STORE -->|"Live OffsetState"| RECT
        STORE -->|"Active Highlight"| FLOAT_PAD
        STORE -->|"requestRender() + HUD"| OUT_ACT
    end

    subgraph INJECT["5. Reverse Desktop Input Path (G to V)"]
        PTR["Mouse / Hover / Scroll / Touch\n& Non-Hotkey Keyboard Events"]
        REMAP["InputCoordinateMapper\nremapMotionEvent(G to V)"]
        SHIZ["ShizukuSessionManager\nBinder IPC (IDisplayOffsetService)"]
        SVC["DisplayOffsetUserService (UID 2000)\nHiddenApiBridge + InputManagerGlobal"]
        PTR --> REMAP --> SHIZ --> SVC
        RECT -.->|"Shared DisplayRect\n(0 px Alignment Error)"| REMAP
        SVC ==>|"injectInputEvent(displayId = V)"| VD_APPS
    end
```

---

## 2. System Context & Process Boundaries

AndBlink spans two OS processes—the standard **AndBlink App Process** (kept alive in the background by `GlassesSessionService`) and a privileged **Shizuku UserService Process** (`UID 2000` shell or `UID 0` root)—bridged by `ShizukuProvider`, Binder IPC (`IDisplayOffsetService`), and a zero-copy GPU `Surface` / `BufferQueue`.

```mermaid
flowchart TB
    subgraph HW["External Hardware & Peripherals"]
        GLASSES["USB-C Display Glasses\n(DP Alt Mode — Display G)"]
        KB_MOUSE["Physical Keyboard & Mouse"]
        GAMEPAD["Bluetooth Gamepad / Controller"]
        PHONE["Phone Touchscreen (Display 0)"]
    end

    subgraph APP["AndBlink App Process (com.andblink.displayoffset)"]
        APP_CLASS["AndBlinkApplication"]
        SHIZ_PROV["ShizukuProvider\n(Manifest Binder Receiver)"]

        subgraph SERVICE_PKG["service package"]
            FGS["GlassesSessionService\n(specialUse Foreground Service\n+ Ongoing Stop Notification)"]
        end

        subgraph UI_PKG["ui package"]
            MAIN["MainActivity\n(Phone Companion Dashboard)"]
            FLOAT["FloatingPresetOverlay\n(Display 0 Compass Overlay:\n0,0 + P1..P4 over other apps)"]
            OUT_ACT["GlassesOutputActivity\n(Fullscreen Glasses Host Display G\n& Local Preview Display 0)"]
        end

        subgraph GL_PKG["gl package"]
            GLVIEW["GlassesGLSurfaceView"]
            RENDERER["OffsetGLRenderer"]
        end

        subgraph INPUT_PKG["input package"]
            CTRL["OffsetInputController"]
            MAPPER["InputCoordinateMapper"]
        end

        subgraph STATE_PKG["state & model packages"]
            STORE["OffsetStore\n(StateFlow of OffsetState)"]
            RES["ResolutionPreset\n(16:9, 16:10, 3:2, 4:3, 5:4 + Custom)"]
        end

        subgraph SHIZUKU_CLIENT["shizuku package (Client)"]
            MGR["ShizukuSessionManager"]
        end
    end

    subgraph SHIZUKU_PROC["Privileged Shizuku UserService Process (UID 2000 / 0)"]
        SVC["DisplayOffsetUserService\n(IDisplayOffsetService.Stub)"]
        BRIDGE["HiddenApiBridge"]
        SHELL_CTX["ShellContextWrapper"]
    end

    subgraph EXT["External Android & Runtime Components"]
        SHIZUKU_DAEMON["Shizuku Daemon / SDK\n(dev.rikka.shizuku)"]
        PREFS["Android SharedPreferences"]
        CHOREO["Android Choreographer\n(VSync Ticker)"]
        GLES["OpenGL ES 2.0 &\nSurfaceTexture / BufferQueue"]
        WM["Android WindowManager &\nWindowContext (TYPE_APPLICATION_OVERLAY)"]
        NM["Android NotificationManager"]
        DM["Android DisplayManager &\nVirtualDisplay"]
        IM["Android InputManagerGlobal\n(Hidden API)"]
        AM["Android am / appops / cmd activity CLI\n& PackageManager"]
        DESKTOP["Android Desktop Mode &\nTarget Apps (on VirtualDisplay V)"]
    end

    %% Hardware inputs & outputs
    PHONE --> MAIN
    PHONE --> FLOAT
    KB_MOUSE --> MAIN
    KB_MOUSE --> OUT_ACT
    GAMEPAD --> MAIN
    GAMEPAD --> OUT_ACT
    OUT_ACT -->|"Fullscreen --windowingMode 1 Output"| GLASSES
    OUT_ACT -.->|"Local Preview Output"| PHONE

    %% App internal wiring
    APP_CLASS --> STORE
    APP_CLASS --> MGR
    MAIN --> STORE
    MAIN --> RES
    MAIN --> MGR
    MAIN --> CTRL
    MAIN -->|"startForegroundService / stopService"| FGS
    MAIN -.->|"Launches Local Preview"| OUT_ACT
    FGS -->|"Launches via Shizuku & monitors unplug"| OUT_ACT
    FGS -->|"Hosts TYPE_APPLICATION_OVERLAY on Display 0"| FLOAT
    FGS --> STORE
    FGS --> MGR
    FLOAT --> STORE
    FLOAT -->|"addView (Display 0)"| WM
    OUT_ACT --> GLVIEW
    OUT_ACT --> STORE
    OUT_ACT --> MGR
    GLVIEW --> RENDERER
    GLVIEW --> CTRL
    GLVIEW --> MAPPER
    GLVIEW --> STORE
    GLVIEW --> MGR
    RENDERER --> MAPPER
    RENDERER --> STORE

    %% External app-side integrations
    STORE <--> PREFS
    MAIN --> CHOREO
    GLVIEW --> CHOREO
    MAIN -->|"Detects glasses (ignores AndBlinkDesktop)"| DM
    FGS -->|"Watches onDisplayRemoved"| DM
    FGS -->|"Ongoing Notification + Stop Action"| NM
    RENDERER <--> GLES
    SHIZ_PROV <-->|"Receives Shizuku Binder"| SHIZUKU_DAEMON
    MGR <-->|"Permission & UserService Binding"| SHIZUKU_DAEMON

    %% Cross-process IPC & zero-copy Surface
    MGR <-->|"Binder IPC\n(IDisplayOffsetService AIDL)"| SVC
    GLES -.->|"Zero-copy Surface passed via Binder"| DM

    %% Privileged process integrations
    SVC --> BRIDGE
    SVC --> SHELL_CTX
    BRIDGE --> SHELL_CTX
    BRIDGE -->|"Creates/Resizes VirtualDisplay\n(4-tier flag fallback)"| DM
    BRIDGE -->|"Injects remapped Key/MotionEvents\n& KEYCODE_HOME"| IM
    SVC -->|"Launches Apps & Fullscreen GlassesOutputActivity"| AM
    DM --> DESKTOP
    IM --> DESKTOP
    AM --> DESKTOP
    DESKTOP -->|"Renders frames to Surface"| GLES
```

---

## 3. Full Project Class Structure

This diagram maps every class, interface, object, and data model in the repository alongside simplified `<<External>>` nodes for the framework and library components they extend or depend on.

```mermaid
classDiagram
    direction TB

    namespace App {
        class AndBlinkApplication {
            +OffsetStore offsetStore
            +ShizukuSessionManager shizukuManager
            +onCreate()
            +onTerminate()
        }
    }

    namespace ServicePkg {
        class GlassesSessionService {
            -OffsetStore offsetStore
            -ShizukuSessionManager shizukuManager
            -DisplayManager displayManager
            -NotificationManager notificationManager
            -Int activeGlassesDisplayId
            -FloatingPresetOverlay floatingOverlay
            +onStartCommand(Intent, Int, Int) Int
            +onDestroy()
            -launchFullscreenOnGlasses(Int, String)
            -showFloatingOverlay()
            -hideFloatingOverlay()
            -observeSessionForNotification()
            -stopSelfIfIdle()
            -stopAllAndSelf()
            +start(Context, Int)$
            +ensureRunning(Context, Int)$
            +showFloatingWidget(Context)$
            +toggleFloatingWidget(Context)$
            +hideFloatingWidget(Context)$
            +stop(Context)$
        }
    }

    namespace UI {
        class MainActivity {
            -ActivityMainBinding binding
            -OffsetStore offsetStore
            -ShizukuSessionManager shizukuManager
            -DisplayManager displayManager
            -OffsetInputController inputController
            -List~Pair~ quickRatioChips
            -applyResolutionConfig(Int, Int, Int)
            -showCustomResolutionDialog()
            -Display detectedGlassesDisplay
            +dispatchKeyEvent(KeyEvent) Boolean
            +dispatchGenericMotionEvent(MotionEvent) Boolean
            -refreshConnectedDisplays()
            -startOnGlasses()
            -startLocalPreview()
            -showAppPickerDialog()
        }

        class FloatingPresetOverlay {
            -WindowManager windowManager
            -OffsetStore offsetStore
            -Boolean collapsed
            +show()
            +teardown()
            -buildExpandedPad() GridLayout
            -buildCollapsedPill() TextView
            -updateActiveHighlights(OffsetState)
            -attachDragAndTapListener(View, Function0)
        }

        class GlassesOutputActivity {
            -OffsetStore offsetStore
            -ShizukuSessionManager shizukuManager
            -GlassesGLSurfaceView glSurfaceView
            -TextView hudBadge
            -Boolean virtualDisplayCreated
            +onWindowFocusChanged(Boolean)
            +dispatchKeyEvent(KeyEvent) Boolean
            +dispatchGenericMotionEvent(MotionEvent) Boolean
            +onTouchEvent(MotionEvent) Boolean
            -enterImmersiveFullscreen()
            -attachVirtualDisplayToSurface(Surface)
            -observeOffsetState()
            -showTransientHud(String)
            +finishActiveInstance()$
            +createIntent(Context, Int, Boolean) Intent$
        }
    }

    namespace GL {
        class GlassesGLSurfaceView {
            -OffsetInputController inputController
            -OffsetGLRenderer renderer
            -Float stickVx
            -Float stickVy
            +dispatchKeyEvent(KeyEvent) Boolean
            +onGenericMotionEvent(MotionEvent) Boolean
            +onTouchEvent(MotionEvent) Boolean
            +releaseRenderer()
            -forwardRemappedMotion(MotionEvent) Boolean
            -applyCommand(OffsetCommand, String)
        }

        class OffsetGLRenderer {
            +Int viewportWidth
            +Int viewportHeight
            +DisplayRect lastDisplayRect
            -SurfaceTexture surfaceTexture
            -Surface outputSurface
            -Int surfaceBufferWidth
            -Int surfaceBufferHeight
            -Int oesTextureId
            +onSurfaceCreated(GL10, EGLConfig)
            +onSurfaceChanged(GL10, Int, Int)
            +onFrameAvailable(SurfaceTexture)
            +onDrawFrame(GL10)
            +release()
        }
    }

    namespace Input {
        class OffsetInputController {
            -Float deadzone
            -Boolean leftBumperHeld
            -Boolean rightBumperHeld
            +handleKeyEvent(KeyEvent, Float, Float, Boolean) KeyHandleResult
            ~handleKey(Int, Int, Boolean, Boolean, Boolean, Float, Float, Boolean) KeyHandleResult
            +handleJoystickMotion(MotionEvent, Float, Float, Float, Boolean) List~OffsetCommand~
            ~applyDeadzoneCurve(Float) Float
        }

        class KeyHandleResult {
            <<data>>
            +Boolean consumed
            +OffsetCommand command
            +String hudMessage
        }

        class OffsetCommand {
            <<sealed interface>>
        }

        class InputCoordinateMapper {
            <<object>>
            +computeDisplayRect(...) DisplayRect
            +mapPointToVirtual(...) MappedPoint
            +remapMotionEvent(...) MotionEvent
        }
    }

    namespace StateAndModel {
        class OffsetStore {
            +StateFlow~OffsetState~ state
            +OffsetState current
            +nudge(Float, Float)
            +setOffset(Float, Float)
            +resetOffset()
            +adjustScale(Float)
            +toggleGuides() Boolean
            +toggleOffsetLock() Boolean
            +recallPreset(Int) OffsetPreset
            +savePreset(Int) OffsetPreset
            +setVirtualDisplayConfig(Int, Int, Int, Boolean)
            +setActiveSession(Int, Int)
            +setFloatingWidgetVisible(Boolean)
            +getFloatingWidgetPosition(Int, Int) Pair
            +setFloatingWidgetPosition(Int, Int)
        }

        class OffsetState {
            <<data>>
            +Float offsetX
            +Float offsetY
            +Float scale
            +Float stepPx
            +Float coarseStepPx
            +Float stickSpeedPxPerSec
            +Boolean showGuides
            +Boolean offsetLockMode
            +Int virtualWidth
            +Int virtualHeight
            +Int virtualDpi
            +Boolean showSystemDecorations
            +Int activeVirtualDisplayId
            +Int targetGlassesDisplayId
            +List~OffsetPreset~ presets
        }

        class OffsetPreset {
            <<data>>
            +Int slot
            +String label
            +Float offsetX
            +Float offsetY
            +Float scale
        }

        class ResolutionPreset {
            <<data>>
            +Int width
            +Int height
            +Int dpi
            +String aspectRatio
            +String note
            +String label
            +DEFAULT_PRESETS$
            +findMatchingIndex(Int, Int, Int) Int$
        }
    }

    namespace ShizukuIPC {
        class ShizukuSessionManager {
            +StateFlow~ShizukuStatus~ status
            -IDisplayOffsetService service
            -Boolean isBound
            +register()
            +unregister()
            +refreshState()
            +requestPermission()
            +bindUserService()
            +unbindUserService()
            +createVirtualDisplay(...) Int
            +setVirtualDisplaySurface(Surface) Boolean
            +resizeVirtualDisplay(Int, Int, Int) Boolean
            +destroyVirtualDisplay()
            +injectMotionEvent(MotionEvent, Int) Boolean
            +injectKeyEvent(KeyEvent, Int) Boolean
            +launchPackageOnDisplay(String, Int) Boolean
            +launchHomeOnDisplay(Int) Boolean
            +launchGlassesOutputFullscreen(Int, Boolean) Boolean
            +grantOverlayPermission(String) Boolean
        }

        class ShizukuStatus {
            <<data>>
            +ShizukuConnectionState connectionState
            +String detail
            +Int uid
        }

        class ShizukuConnectionState {
            <<enumeration>>
            NOT_RUNNING
            PERMISSION_REQUIRED
            BINDING
            CONNECTED
        }

        class IDisplayOffsetService {
            <<AIDL interface>>
            +destroy()
            +createVirtualDisplay(...) Int
            +setVirtualDisplaySurface(Surface) Boolean
            +resizeVirtualDisplay(Int, Int, Int) Boolean
            +destroyVirtualDisplay()
            +getVirtualDisplayId() Int
            +getStatusSummary() String
            +injectMotionEvent(MotionEvent, Int) Boolean
            +injectKeyEvent(KeyEvent, Int) Boolean
            +launchPackageOnDisplay(String, Int) Boolean
            +launchHomeOnDisplay(Int) Boolean
            +launchGlassesOutputFullscreen(Int, Boolean) Boolean
            +grantOverlayPermission(String) Boolean
        }

        class DisplayOffsetUserService {
            -Context context
            -VirtualDisplay virtualDisplay
            -String statusSummary
            +createVirtualDisplay(...) Int
            +resizeVirtualDisplay(Int, Int, Int) Boolean
            +injectMotionEvent(MotionEvent, Int) Boolean
            +injectKeyEvent(KeyEvent, Int) Boolean
            +launchPackageOnDisplay(String, Int) Boolean
            +launchHomeOnDisplay(Int) Boolean
            +launchGlassesOutputFullscreen(Int, Boolean) Boolean
            +grantOverlayPermission(String) Boolean
        }

        class HiddenApiBridge {
            <<object>>
            +createPrivilegedVirtualDisplay(...) VirtualDisplayResult
            +injectInputEvent(InputEvent, Int) Boolean
        }

        class ShellContextWrapper {
            -Boolean isShellUid
            -String effectivePackage
            +getPackageName() String
            +getOpPackageName() String
            +getAttributionSource() AttributionSource
        }
    }

    namespace ExternalSystems {
        class AndroidAppFramework {
            <<External>>
            Application & AppCompatActivity
            Service & NotificationManager
            WindowManager & WindowContext
            GLSurfaceView & ContextWrapper
        }
        class SharedPreferences {
            <<External>>
            Persistent key-value storage
        }
        class Choreographer {
            <<External>>
            VSync frame callback ticker
        }
        class OpenGLES_SurfaceTexture {
            <<External>>
            GLES20 & GL_TEXTURE_EXTERNAL_OES
            SurfaceTexture & Surface
        }
        class ShizukuSDK {
            <<External>>
            dev.rikka.shizuku.Shizuku
            rikka.shizuku.ShizukuProvider
            UserService binder host
        }
        class AndroidDisplayManager {
            <<External>>
            DisplayManager & VirtualDisplay
            VirtualDisplayConfig
        }
        class AndroidInputManager {
            <<External>>
            InputManagerGlobal - Hidden API
            InputEvent.setDisplayId
        }
        class AndroidActivityShell {
            <<External>>
            PackageManager
            am start, appops & cmd activity CLI
        }
    }

    %% Inheritance & implementations
    AndroidAppFramework <|-- AndBlinkApplication
    AndroidAppFramework <|-- GlassesSessionService
    AndroidAppFramework <|-- MainActivity
    AndroidAppFramework <|-- GlassesOutputActivity
    AndroidAppFramework <|-- GlassesGLSurfaceView
    AndroidAppFramework <|-- ShellContextWrapper
    IDisplayOffsetService <|.. DisplayOffsetUserService : implements Stub

    %% App ownership
    AndBlinkApplication *-- OffsetStore
    AndBlinkApplication *-- ShizukuSessionManager

    %% State & model relationships
    OffsetStore *-- OffsetState
    OffsetState *-- "4" OffsetPreset
    OffsetStore --> SharedPreferences : persists

    %% UI & Service relationships
    MainActivity --> OffsetStore
    MainActivity --> ResolutionPreset
    MainActivity --> ShizukuSessionManager
    MainActivity *-- OffsetInputController
    MainActivity --> Choreographer
    MainActivity --> AndroidDisplayManager : listens for glasses
    MainActivity ..> GlassesSessionService : starts/stops Foreground Service
    MainActivity ..> GlassesOutputActivity : launches Local Preview

    GlassesSessionService --> OffsetStore
    GlassesSessionService --> ShizukuSessionManager
    GlassesSessionService --> AndroidDisplayManager : watches unplug
    GlassesSessionService *-- FloatingPresetOverlay : hosts on Display 0
    GlassesSessionService ..> GlassesOutputActivity : launches fullscreen on Display G & stops on teardown

    FloatingPresetOverlay --> OffsetStore : recalls/saves presets & persists pos
    FloatingPresetOverlay --> AndroidAppFramework : WindowContext TYPE_APPLICATION_OVERLAY

    GlassesOutputActivity --> OffsetStore
    GlassesOutputActivity --> ShizukuSessionManager
    GlassesOutputActivity *-- GlassesGLSurfaceView

    %% GL & Input relationships
    GlassesGLSurfaceView *-- OffsetGLRenderer
    GlassesGLSurfaceView *-- OffsetInputController
    GlassesGLSurfaceView --> OffsetStore
    GlassesGLSurfaceView --> ShizukuSessionManager
    GlassesGLSurfaceView --> InputCoordinateMapper
    GlassesGLSurfaceView --> Choreographer

    OffsetGLRenderer --> OffsetStore
    OffsetGLRenderer --> InputCoordinateMapper
    OffsetGLRenderer --> OpenGLES_SurfaceTexture

    OffsetInputController ..> KeyHandleResult : returns
    OffsetInputController ..> OffsetCommand : produces
    KeyHandleResult --> OffsetCommand

    %% Shizuku & privileged backend relationships
    ShizukuSessionManager *-- ShizukuStatus
    ShizukuStatus --> ShizukuConnectionState
    ShizukuSessionManager --> ShizukuSDK : binds UserService
    ShizukuSessionManager --> IDisplayOffsetService : Binder IPC proxy

    DisplayOffsetUserService --> HiddenApiBridge
    DisplayOffsetUserService --> ShellContextWrapper
    DisplayOffsetUserService --> AndroidActivityShell
    HiddenApiBridge --> ShellContextWrapper
    HiddenApiBridge --> AndroidDisplayManager
    HiddenApiBridge --> AndroidInputManager
```

---

## 4. Rendering, Input & State Subsystem (Detailed)

A closer look at how `GlassesSessionService` and `GlassesOutputActivity` (Display Glasses `G` in `--windowingMode 1` fullscreen, or Local Preview on Display `0`) host `GlassesGLSurfaceView`, the `OffsetCommand` hierarchy, and how `OffsetGLRenderer` and `GlassesGLSurfaceView` share `InputCoordinateMapper` as the single source of truth so rendered pixels and injected clicks stay 1:1 aligned across all aspect ratios and live resizes.

```mermaid
classDiagram
    direction LR

    class GlassesSessionService {
        +onStartCommand(Intent, Int, Int) Int
        -launchFullscreenOnGlasses(Int, String)
        -observeSessionForNotification()
        -stopSessionAndSelf()
    }

    class GlassesOutputActivity {
        +onWindowFocusChanged(Boolean)
        +dispatchKeyEvent(KeyEvent) Boolean
        +dispatchGenericMotionEvent(MotionEvent) Boolean
        +onTouchEvent(MotionEvent) Boolean
        +finishActiveInstance()$
    }

    class GlassesGLSurfaceView {
        +dispatchKeyEvent(KeyEvent) Boolean
        +onGenericMotionEvent(MotionEvent) Boolean
        +onTouchEvent(MotionEvent) Boolean
        +releaseRenderer()
        -forwardRemappedMotion(MotionEvent) Boolean
        -applyCommand(OffsetCommand, String)
    }

    class OffsetGLRenderer {
        +Int viewportWidth
        +Int viewportHeight
        +DisplayRect lastDisplayRect
        -Int surfaceBufferWidth
        -Int surfaceBufferHeight
        -Int texProgram
        -Int guideProgram
        -AtomicBoolean frameAvailable
        +onSurfaceCreated(GL10, EGLConfig)
        +onSurfaceChanged(GL10, Int, Int)
        +onFrameAvailable(SurfaceTexture)
        +onDrawFrame(GL10)
        +release()
    }

    class InputCoordinateMapper {
        <<object>>
        +computeDisplayRect(viewportW, viewportH, virtualW, virtualH, offsetX, offsetY, scale, fitToViewport) DisplayRect
        +mapPointToVirtual(glassesX, glassesY, rect, virtualW, virtualH) MappedPoint
        +remapMotionEvent(source, rect, virtualW, virtualH) MotionEvent
    }

    class DisplayRect {
        <<data>>
        +Float leftPx
        +Float topPx
        +Float rightPx
        +Float bottomPx
        +Float effectiveScale
        +Float widthPx
        +Float heightPx
    }

    class MappedPoint {
        <<data>>
        +Float x
        +Float y
        +Boolean insideVirtualDisplay
    }

    class OffsetInputController {
        -Float deadzone
        -Boolean leftBumperHeld
        -Boolean rightBumperHeld
        -Int lastHatX
        -Int lastHatY
        +handleKeyEvent(...) KeyHandleResult
        ~handleKey(...) KeyHandleResult
        +handleJoystickMotion(...) List~OffsetCommand~
        ~applyDeadzoneCurve(Float) Float
    }

    class OffsetCommand {
        <<sealed interface>>
    }
    class Nudge {
        <<data>>
        +Float dx
        +Float dy
    }
    class Reset {
        <<data object>>
    }
    class AdjustScale {
        <<data>>
        +Float delta
    }
    class RecallPreset {
        <<data>>
        +Int slot
    }
    class SavePreset {
        <<data>>
        +Int slot
    }
    class ToggleGuides {
        <<data object>>
    }
    class ToggleOffsetLock {
        <<data object>>
    }
    class ContinuousVelocity {
        <<data>>
        +Float vxPxPerSec
        +Float vyPxPerSec
    }

    class ExternalGL_Input {
        <<External>>
        GLSurfaceView.Renderer
        SurfaceTexture.OnFrameAvailableListener
        GLES20 & SurfaceTexture & Surface
        WindowManager & WindowInsetsController
        Android KeyEvent & MotionEvent
        Choreographer.FrameCallback
    }

    OffsetCommand <|.. Nudge
    OffsetCommand <|.. Reset
    OffsetCommand <|.. AdjustScale
    OffsetCommand <|.. RecallPreset
    OffsetCommand <|.. SavePreset
    OffsetCommand <|.. ToggleGuides
    OffsetCommand <|.. ToggleOffsetLock
    OffsetCommand <|.. ContinuousVelocity

    GlassesSessionService ..> GlassesOutputActivity : launches fullscreen on Display G
    GlassesOutputActivity *-- GlassesGLSurfaceView : fitToViewport = false on G / true on 0
    GlassesGLSurfaceView *-- OffsetGLRenderer
    GlassesGLSurfaceView *-- OffsetInputController
    GlassesGLSurfaceView --> InputCoordinateMapper : remaps MotionEvent
    OffsetGLRenderer --> InputCoordinateMapper : computes quad rect
    OffsetGLRenderer o-- DisplayRect : exposes lastDisplayRect
    InputCoordinateMapper *-- DisplayRect : nested
    InputCoordinateMapper *-- MappedPoint : nested
    OffsetInputController ..> OffsetCommand : emits

    ExternalGL_Input <|.. OffsetGLRenderer
    ExternalGL_Input <-- GlassesGLSurfaceView : VSync & raw input
    ExternalGL_Input <-- GlassesOutputActivity : systemBars & captionBar hide
```

---

## 5. Shizuku IPC & Privileged Hidden-API Subsystem (Detailed)

This diagram isolates the cross-process boundary between the unprivileged app (receiving its binder via `ShizukuProvider`) and the Shizuku `UserService`, including the 4-tier `VirtualDisplay` fallback, live resizing, `SYSTEM_ALERT_WINDOW` auto-grant via `appops`, UID-aware `ShellContextWrapper`, `KEYCODE_HOME` injection, and `am start --display` app launching.

```mermaid
classDiagram
    direction TB

    class ShizukuSessionManager {
        +StateFlow~ShizukuStatus~ status
        -UserServiceArgs userServiceArgs
        -ServiceConnection serviceConnection
        -IDisplayOffsetService service
        +register()
        +unregister()
        +refreshState()
        +requestPermission()
        +bindUserService()
        +unbindUserService()
        +createVirtualDisplay(...) Int
        +setVirtualDisplaySurface(Surface) Boolean
        +resizeVirtualDisplay(Int, Int, Int) Boolean
        +destroyVirtualDisplay()
        +injectMotionEvent(MotionEvent, Int) Boolean
        +injectKeyEvent(KeyEvent, Int) Boolean
        +launchPackageOnDisplay(String, Int) Boolean
        +launchHomeOnDisplay(Int) Boolean
        +launchGlassesOutputFullscreen(Int, Boolean) Boolean
    }

    class IDisplayOffsetService {
        <<AIDL interface>>
        +destroy()
        +createVirtualDisplay(name, w, h, dpi, surface, showDecor) Int
        +setVirtualDisplaySurface(surface) Boolean
        +resizeVirtualDisplay(w, h, dpi) Boolean
        +destroyVirtualDisplay()
        +getVirtualDisplayId() Int
        +getStatusSummary() String
        +injectMotionEvent(event, targetDisplayId) Boolean
        +injectKeyEvent(event, targetDisplayId) Boolean
        +launchPackageOnDisplay(packageName, targetDisplayId) Boolean
        +launchHomeOnDisplay(targetDisplayId) Boolean
        +launchGlassesOutputFullscreen(glassesDisplayId, fitToViewport) Boolean
        +grantOverlayPermission(packageName) Boolean
    }

    class DisplayOffsetUserService {
        -Context context
        -Any lock
        -VirtualDisplay virtualDisplay
        -String statusSummary
        -resolveSystemContext() Context$
        -releaseInternal()
    }

    class HiddenApiBridge {
        <<object>>
        +createPrivilegedVirtualDisplay(...) VirtualDisplayResult
        +injectInputEvent(InputEvent, Int) Boolean
        -obtainDisplayManager(Context) DisplayManager
        -invokeCreateVirtualDisplay(...) VirtualDisplay
        -setDisplayId(InputEvent, Int)
        -resolveInputInjector() Pair
    }

    class VirtualDisplayResult {
        <<data>>
        +VirtualDisplay virtualDisplay
        +String tierDescription
        +Int appliedFlags
    }

    class ShellContextWrapper {
        -Boolean isShellUid
        -String effectivePackage
        +getPackageName() String
        +getOpPackageName() String
        +getAttributionSource() AttributionSource
    }

    class ShizukuRuntime {
        <<External>>
        rikka.shizuku.Shizuku
        rikka.shizuku.ShizukuProvider
        Binder IPC & UserService launcher
    }

    class AOSPDisplayAPIs {
        <<External>>
        DisplayManager
        VirtualDisplayConfig.Builder - API 34+
        VirtualDisplay - 4 flag fallback tiers
    }

    class AOSPInputAPIs {
        <<External>>
        InputManagerGlobal - API 34+
        InputManager - API 31 to 33
        InputEvent.setDisplayId()
    }

    class AOSPActivityShell {
        <<External>>
        ActivityThread.getSystemContext()
        PackageManager
        am start / appops / cmd activity CLI
    }

    ShizukuSessionManager --> ShizukuRuntime : permissions & bindUserService
    ShizukuSessionManager --> IDisplayOffsetService : calls via Binder proxy
    IDisplayOffsetService <|.. DisplayOffsetUserService : extends Stub

    DisplayOffsetUserService --> HiddenApiBridge : VirtualDisplay + Input + KEYCODE_HOME
    DisplayOffsetUserService --> ShellContextWrapper : resolves package component
    DisplayOffsetUserService --> AOSPActivityShell : am start --display & appops set
    HiddenApiBridge *-- VirtualDisplayResult : nested
    HiddenApiBridge --> ShellContextWrapper : wraps Context for UID 2000
    HiddenApiBridge --> AOSPDisplayAPIs : reflection + public API
    HiddenApiBridge --> AOSPInputAPIs : reflection
```

---

## 6. Runtime Interaction Flow (Startup, Live Resize, Render Loop, Input Loop & Teardown)

```mermaid
sequenceDiagram
    actor User
    participant Main as MainActivity (Phone)
    participant FGS as GlassesSessionService (Foreground Service)
    participant Host as GlassesOutputActivity (Display G)
    participant GLView as GlassesGLSurfaceView
    participant Renderer as OffsetGLRenderer
    participant Store as OffsetStore
    participant Shizuku as ShizukuSessionManager
    participant Svc as DisplayOffsetUserService
    participant Android as Android OS (WindowManager / DisplayManager / InputManagerGlobal / Desktop)
    participant Glasses as Display Glasses

    %% Session Startup
    User->>Main: Tap "Start on Glasses"
    Main->>FGS: startForegroundService(ACTION_START, displayId = G)
    FGS->>Android: startForeground(SPECIAL_USE) + ongoing notification (with Stop action)
    FGS->>Shizuku: launchGlassesOutputFullscreen(displayId = G, fitToViewport = false)
    Shizuku->>Svc: Binder IPC: am start --display G --windowingMode 1 GlassesOutputActivity
    Svc->>Android: Launch GlassesOutputActivity in WINDOWING_MODE_FULLSCREEN (independent taskAffinity)
    Android->>Host: Hide Display G Taskbar & StatusBar via WindowInsetsControllerCompat
    Host->>GLView: Create GLSurfaceView (fitToViewport = false) & OffsetGLRenderer
    Renderer->>Renderer: onSurfaceCreated() creates SurfaceTexture + Surface
    Renderer-->>Host: onSurfaceReady(surface)
    Host->>Shizuku: createVirtualDisplay(w, h, dpi, surface, showDecor)
    Shizuku->>Svc: Binder IPC: createVirtualDisplay(surface)
    Svc->>Android: HiddenApiBridge -> DisplayManager (Tier 1 Trusted Desktop)
    Android-->>Svc: VirtualDisplay (displayId = V, Desktop UI auto-started)
    Svc-->>Shizuku: displayId = V
    Host->>Store: setActiveSession(V, G)
    Store-->>FGS: Update ongoing notification with displayId & resolution

    %% Live Resolution / Aspect Ratio Switch
    opt User switches ratio chip (16:9 / 16:10 / 3:2 / 4:3 / 5:4) or More/Custom dialog mid-session
        User->>Main: Tap quick ratio chip or apply Custom W×H / DPI
        Main->>Store: setVirtualDisplayConfig(w, h, dpi, showDecor)
        Main->>Shizuku: resizeVirtualDisplay(w, h, dpi)
        Shizuku->>Svc: Binder IPC: VirtualDisplay.resize(w, h, dpi)
        Store-->>Renderer: onDrawFrame updates SurfaceTexture.setDefaultBufferSize(w, h)
    end

    %% Render Loop (continues even if User switches away from or closes MainActivity)
    loop Zero-copy Frame Pipeline (survives phone app switches)
        Android->>Renderer: New desktop frame in BufferQueue -> onFrameAvailable()
        Renderer->>GLView: requestRender() (RENDERMODE_WHEN_DIRTY)
        Renderer->>Store: Read OffsetState (offsetX, offsetY, scale, virtualW, virtualH, guides)
        Renderer->>Renderer: InputCoordinateMapper.computeDisplayRect()
        Renderer->>Glasses: GLES20 draw shifted OES quad over #000000 black
    end

    %% Input Loop
    alt Offset Hotkey or Gamepad Pan (Ctrl+Alt+Arrows / L1+Stick)
        User->>GLView: KeyEvent / Joystick MotionEvent (on Glasses or Phone)
        GLView->>GLView: OffsetInputController -> OffsetCommand
        GLView->>Store: nudge / adjustScale / preset / toggle
        Store-->>Host: StateFlow emits updated OffsetState
        Host->>Glasses: requestRender() + transient HUD badge
    else Normal Pointer / Touch / Keyboard Input
        User->>GLView: Mouse / Touch / KeyEvent
        GLView->>GLView: InputCoordinateMapper.remapMotionEvent(G -> V)
        GLView->>Shizuku: injectMotionEvent / injectKeyEvent(displayId = V)
        Shizuku->>Svc: Binder IPC
        Svc->>Android: InputManagerGlobal.injectInputEvent(displayId = V)
    end

    %% Teardown
    alt Stop Button (App or Notification) or Glasses Unplugged (onDisplayRemoved)
        User->>FGS: Tap "Stop" (Dashboard or Notification) or unplug USB-C glasses
        FGS->>Host: finishActiveInstance()
        Host->>GLView: onPause() & releaseRenderer()
        Host->>Shizuku: destroyVirtualDisplay()
        Shizuku->>Svc: Release VirtualDisplay V
        Host->>Store: setActiveSession(-1, -1)
        FGS->>Android: stopForeground(REMOVE) & stopSelf()
    end
```
