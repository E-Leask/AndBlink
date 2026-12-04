# AndBlink Architecture & Class Diagrams

This document describes the class structure of **AndBlink** and how its internal packages interact with external Android, Shizuku, OpenGL ES, and hardware components. All diagrams use standard GitHub-compatible [Mermaid](https://mermaid.js.org/) syntax.

---

## 1. System Context & Process Boundaries

AndBlink spans two OS processes—the standard **AndBlink App Process** and a privileged **Shizuku UserService Process** (UID `2000` shell or UID `0` root)—bridged by Binder IPC (`IDisplayOffsetService`) and a zero-copy GPU `Surface` / `BufferQueue`.

```mermaid
flowchart TB
    subgraph HW["External Hardware & Peripherals"]
        GLASSES["USB-C Display Glasses<br/>(DP Alt Mode)"]
        KB_MOUSE["Physical Keyboard & Mouse"]
        GAMEPAD["Bluetooth Gamepad / Controller"]
        PHONE["Phone Touchscreen"]
    end

    subgraph APP["AndBlink App Process (com.andblink.displayoffset)"]
        APP_CLASS["AndBlinkApplication"]

        subgraph UI_PKG["ui package"]
            MAIN["MainActivity<br/>(Phone Dashboard)"]
            OUTPUT["GlassesOutputActivity<br/>(Fullscreen Host)"]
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
            STORE["OffsetStore<br/>(StateFlow&lt;OffsetState&gt;)"]
        end

        subgraph SHIZUKU_CLIENT["shizuku package (Client)"]
            MGR["ShizukuSessionManager"]
        end
    end

    subgraph SHIZUKU_PROC["Privileged Shizuku UserService Process (UID 2000 / 0)"]
        SVC["DisplayOffsetUserService<br/>(IDisplayOffsetService.Stub)"]
        BRIDGE["HiddenApiBridge"]
        SHELL_CTX["ShellContextWrapper"]
    end

    subgraph EXT["External Android & Runtime Components"]
        SHIZUKU_DAEMON["Shizuku Daemon / SDK<br/>(dev.rikka.shizuku)"]
        PREFS["Android SharedPreferences"]
        CHOREO["Android Choreographer<br/>(VSync Ticker)"]
        GLES["OpenGL ES 2.0 &<br/>SurfaceTexture / BufferQueue"]
        DM["Android DisplayManager &<br/>VirtualDisplay"]
        IM["Android InputManagerGlobal<br/>(Hidden API)"]
        AM["Android ActivityManager /<br/>PackageManager / am CLI"]
        DESKTOP["Android Desktop Mode &<br/>Target Apps (on VirtualDisplay)"]
    end

    %% Hardware inputs & outputs
    PHONE --> MAIN
    KB_MOUSE --> MAIN
    KB_MOUSE --> OUTPUT
    GAMEPAD --> MAIN
    GAMEPAD --> OUTPUT
    OUTPUT -->|"Fullscreen Display Output"| GLASSES

    %% App internal wiring
    APP_CLASS --> STORE
    APP_CLASS --> MGR
    MAIN --> STORE
    MAIN --> MGR
    MAIN --> CTRL
    MAIN -->|"Launches via ActivityOptions<br/>(launchDisplayId)"| OUTPUT
    OUTPUT --> GLVIEW
    OUTPUT --> STORE
    OUTPUT --> MGR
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
    MAIN -->|"Detects external displays"| DM
    RENDERER <--> GLES
    MGR <-->|"Permission & UserService Binding"| SHIZUKU_DAEMON

    %% Cross-process IPC & zero-copy Surface
    MGR <-->|"Binder IPC<br/>(IDisplayOffsetService AIDL)"| SVC
    GLES -.->|"Zero-copy Surface passed via Binder"| DM

    %% Privileged process integrations
    SVC --> BRIDGE
    SVC --> SHELL_CTX
    BRIDGE --> SHELL_CTX
    BRIDGE -->|"Creates/Manages VirtualDisplay<br/>(4-tier flag fallback)"| DM
    BRIDGE -->|"Injects remapped Key/MotionEvents"| IM
    SVC -->|"Launches Desktop Home & Apps"| AM
    DM --> DESKTOP
    IM --> DESKTOP
    AM --> DESKTOP
    DESKTOP -->|"Renders frames to Surface"| GLES
```

---

## 2. Full Project Class Structure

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

    namespace UI {
        class MainActivity {
            -ActivityMainBinding binding
            -OffsetStore offsetStore
            -ShizukuSessionManager shizukuManager
            -DisplayManager displayManager
            -OffsetInputController inputController
            -Display detectedGlassesDisplay
            +dispatchKeyEvent(KeyEvent) Boolean
            +dispatchGenericMotionEvent(MotionEvent) Boolean
            -refreshConnectedDisplays()
            -startOnGlasses()
            -startLocalPreview()
            -showAppPickerDialog()
        }

        class GlassesOutputActivity {
            -OffsetStore offsetStore
            -ShizukuSessionManager shizukuManager
            -GlassesGLSurfaceView glSurfaceView
            -TextView hudBadge
            -Boolean virtualDisplayCreated
            +dispatchKeyEvent(KeyEvent) Boolean
            +dispatchGenericMotionEvent(MotionEvent) Boolean
            -attachVirtualDisplayToSurface(Surface)
            -observeOffsetState()
            -showTransientHud(String)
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
            +injectMotionEvent(MotionEvent, Int) Boolean
            +injectKeyEvent(KeyEvent, Int) Boolean
            +launchPackageOnDisplay(String, Int) Boolean
            +launchHomeOnDisplay(Int) Boolean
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
        }

        class DisplayOffsetUserService {
            -Context context
            -VirtualDisplay virtualDisplay
            -String statusSummary
            +createVirtualDisplay(...) Int
            +injectMotionEvent(MotionEvent, Int) Boolean
            +injectKeyEvent(KeyEvent, Int) Boolean
            +launchPackageOnDisplay(String, Int) Boolean
            +launchHomeOnDisplay(Int) Boolean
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
            PackageManager & ActivityOptions
            am start & monkey CLI
        }
    }

    %% Inheritance & implementations
    AndroidAppFramework <|-- AndBlinkApplication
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

    %% UI relationships
    MainActivity --> OffsetStore
    MainActivity --> ShizukuSessionManager
    MainActivity *-- OffsetInputController
    MainActivity --> Choreographer
    MainActivity --> AndroidDisplayManager : listens for glasses
    MainActivity ..> GlassesOutputActivity : launches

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

## 3. Rendering, Input & State Subsystem (Detailed)

A closer look at the `OffsetCommand` command hierarchy, coordinate-mapping value types (`DisplayRect`, `MappedPoint`), and how `OffsetGLRenderer` and `GlassesGLSurfaceView` share `InputCoordinateMapper` as the single source of truth so rendered pixels and injected clicks stay 1:1 aligned.

```mermaid
classDiagram
    direction LR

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

    GlassesGLSurfaceView *-- OffsetGLRenderer
    GlassesGLSurfaceView *-- OffsetInputController
    GlassesGLSurfaceView --> InputCoordinateMapper : remaps MotionEvent
    OffsetGLRenderer --> InputCoordinateMapper : computes quad rect
    OffsetGLRenderer o-- DisplayRect : exposes lastDisplayRect
    InputCoordinateMapper +-- DisplayRect
    InputCoordinateMapper +-- MappedPoint
    OffsetInputController ..> OffsetCommand : emits

    ExternalGL_Input <|.. OffsetGLRenderer
    ExternalGL_Input <-- GlassesGLSurfaceView : VSync & raw input
```

---

## 4. Shizuku IPC & Privileged Hidden-API Subsystem (Detailed)

This diagram isolates the cross-process boundary between the unprivileged app and the Shizuku `UserService`, including the 4-tier `VirtualDisplay` fallback and UID-aware `ShellContextWrapper`.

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
        +destroyVirtualDisplay()
        +injectMotionEvent(MotionEvent, Int) Boolean
        +injectKeyEvent(KeyEvent, Int) Boolean
        +launchPackageOnDisplay(String, Int) Boolean
        +launchHomeOnDisplay(Int) Boolean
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
    }

    class DisplayOffsetUserService {
        -Context context
        -Any lock
        -VirtualDisplay virtualDisplay
        -String statusSummary
        -resolveSystemContext() Context$
        -runAmStartFallback(String, Int) Boolean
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

    class AOSPActivityAndShell {
        <<External>>
        ActivityThread.getSystemContext()
        PackageManager & ActivityOptions
        am start & monkey CLI
    }

    ShizukuSessionManager --> ShizukuRuntime : permissions & bindUserService
    ShizukuSessionManager --> IDisplayOffsetService : calls via Binder proxy
    IDisplayOffsetService <|.. DisplayOffsetUserService : extends Stub

    DisplayOffsetUserService --> HiddenApiBridge
    DisplayOffsetUserService --> ShellContextWrapper
    DisplayOffsetUserService --> AOSPActivityAndShell

    HiddenApiBridge +-- VirtualDisplayResult
    HiddenApiBridge --> ShellContextWrapper : wraps Context for UID 2000
    HiddenApiBridge --> AOSPDisplayAPIs : reflection + public API
    HiddenApiBridge --> AOSPInputAPIs : reflection
```

---

## 5. Runtime Interaction Flow (Startup, Render Loop & Input Loop)

```mermaid
sequenceDiagram
    actor User
    participant Main as MainActivity
    participant Output as GlassesOutputActivity
    participant GLView as GlassesGLSurfaceView
    participant Renderer as OffsetGLRenderer
    participant Store as OffsetStore
    participant Shizuku as ShizukuSessionManager
    participant Svc as DisplayOffsetUserService
    participant Android as Android OS<br/>(DisplayManager / InputManagerGlobal / Desktop)
    participant Glasses as Display Glasses

    %% Session Startup
    User->>Main: Tap "Start on Glasses"
    Main->>Output: startActivity(launchDisplayId = glassesId)
    Output->>GLView: Create GLSurfaceView & OffsetGLRenderer
    Renderer->>Renderer: onSurfaceCreated() → SurfaceTexture + Surface
    Renderer-->>Output: onSurfaceReady(surface)
    Output->>Shizuku: createVirtualDisplay(w, h, dpi, surface)
    Shizuku->>Svc: Binder IPC: createVirtualDisplay(surface)
    Svc->>Android: HiddenApiBridge → DisplayManager (4-tier fallback)
    Android-->>Svc: VirtualDisplay (displayId = V)
    Svc-->>Shizuku: displayId = V
    Output->>Store: setActiveSession(V, glassesId)
    Output->>Shizuku: launchHomeOnDisplay(V)
    Shizuku->>Svc: launchHomeOnDisplay(V)
    Svc->>Android: Start Secondary Desktop Launcher on display V

    %% Render Loop
    loop Zero-copy Frame Pipeline
        Android->>Renderer: New frame in BufferQueue → onFrameAvailable()
        Renderer->>GLView: requestRender() (RENDERMODE_WHEN_DIRTY)
        Renderer->>Store: Read OffsetState (offsetX, offsetY, scale, guides)
        Renderer->>Renderer: InputCoordinateMapper.computeDisplayRect()
        Renderer->>Glasses: GLES20 draw shifted OES quad over #000000 black
    end

    %% Input Loop
    alt Offset Hotkey or Gamepad Pan (Ctrl+Alt+Arrows / L1+Stick)
        User->>GLView: KeyEvent / Joystick MotionEvent
        GLView->>GLView: OffsetInputController → OffsetCommand
        GLView->>Store: nudge / adjustScale / preset / toggle
        GLView->>Glasses: requestRender() + transient HUD badge
    else Normal Pointer / Touch / Keyboard Input
        User->>GLView: Mouse / Touch / KeyEvent
        GLView->>GLView: InputCoordinateMapper.remapMotionEvent()
        GLView->>Shizuku: injectMotionEvent / injectKeyEvent(displayId = V)
        Shizuku->>Svc: Binder IPC
        Svc->>Android: InputManagerGlobal.injectInputEvent(display = V)
    end
```
