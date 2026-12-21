# AndBlink — Functional Design Specification

**Version:** 0.1 (Draft for Agreement)  
**Target Platform:** Android 12–17 (primary target: Android 17 Desktop Mode + USB-C DP Alt Mode Display Glasses)  
**Companion Architecture Reference:** [`docs/ARCHITECTURE.md`](ARCHITECTURE.md)

---

## 1. Purpose & Core Concept

**AndBlink** intercepts Android Desktop Mode and repositions its rendered pixels on connected **Display Glasses** (birdbath or waveguide micro-OLED glasses) so the user can shift the desktop partially—or completely—off-screen in any direction.

- **Pipeline:** `Android Desktop Mode (VirtualDisplay V)` → `OpenGL ES Pixel-Offset Compositor` → `Display Glasses (Physical Display G)`
- **Exposed Region Behavior:** Any area of the glasses display uncovered by shifting the desktop renders as pure opaque black (`#000000`), turning micro-OLED pixels off so the user sees through that region of the glasses.
- **Interactive Parity:** Mouse, touch, scroll, and keyboard input directed at the shifted desktop remain 1:1 pixel-aligned with the visible image by remapping coordinates (`G → V`) and injecting them into the virtual display through Shizuku.

### Non-Goals & Platform Constraints
- **No Root Required:** Privileged display creation and input injection run via Shizuku (`UID 2000` shell via Wireless Debugging or USB ADB). Shizuku must be restarted after a phone reboot.
- **DRM / Protected Video:** Apps using `FLAG_SECURE` (e.g., Netflix, Disney+) will render black inside a software `VirtualDisplay` due to Android's HDCP enforcement.
- **No Hardware Latency Guarantee:** Software compositing adds ~1 frame (~16 ms at 60 Hz / ~8 ms at 120 Hz) via zero-copy GPU `BufferQueue` transfer.

---

## 2. Coordinate System & Transform Contract

All rendering and input remapping share a single mathematical contract (`InputCoordinateMapper.computeDisplayRect`):

| Term | Definition |
|---|---|
| **Viewport (`viewportW × viewportH`)** | Physical pixel dimensions of the output surface (e.g., `1920 × 1080` on glasses). |
| **Virtual Desktop (`virtualW × virtualH`)** | Resolution of the Android `VirtualDisplay` running Desktop Mode. |
| **Scale (`scale`)** | Uniform zoom factor in `[0.35, 2.00]`. Default `1.00` = 1:1 native pixel mapping on glasses. |
| **Fit-to-Viewport** | `false` on Display Glasses (true 1:1 pixel shift). `true` in Local Preview mode on the phone (aspect-fits the desktop inside the phone screen before applying `scale` and offset). |
| **Offset (`offsetX`, `offsetY`)** | Shift in **output pixels** from centered `(0, 0)`. `+X` moves right (clips right edge off-screen), `-X` moves left, `+Y` moves down, `-Y` moves up. |
| **Bounds** | Clamped to `±1.25 × virtualWidth` horizontally and `±1.25 × virtualHeight` vertically (allows shifting completely off-screen). |

- **Visual Rect (top-left origin, Y down):**
  - `effectiveScale = (fitToViewport ? min(viewportW/virtualW, viewportH/virtualH) : 1.0) * scale`
  - `leftPx = (viewportW - virtualW * effectiveScale) / 2 + offsetX`
  - `topPx = (viewportH - virtualH * effectiveScale) / 2 + offsetY`
- **Inverse Pointer Mapping (`G → V`):**
  - `vx = (glassesX - leftPx) / effectiveScale`
  - `vy = (glassesY - topPx) / effectiveScale`
  - A pointer event hits the virtual desktop iff `0 ≤ vx ≤ virtualW` and `0 ≤ vy ≤ virtualH`.

---

## 3. Section-by-Section Functional Specification

The app has two surfaces: the **Phone Companion Dashboard** (`MainActivity`, organized into 5 cards) and the **Glasses Output Host** (`GlassesOutputActivity`, fullscreen OpenGL ES canvas).

---

### Section 1: Shizuku Privileged Bridge (Phone Dashboard — Card 1)

**Purpose:** Establish and monitor the privileged `DisplayOffsetUserService` required for trusted `VirtualDisplay` creation, input injection, and cross-display app launching.

#### Connection State Machine
| State | Indicator Color | User-Facing Behavior |
|---|---|---|
| `NOT_RUNNING` | Red | Shizuku daemon is not active. Prompts user to start Shizuku via Wireless ADB or USB. Session launch buttons are disabled. |
| `PERMISSION_REQUIRED` | Amber | Shizuku is running (`UID 2000`/`0`) but AndBlink is not authorized. Tapping **Grant / Connect Shizuku** triggers the native Shizuku permission dialog. |
| `BINDING` | Cyan | Permission granted; binding `DisplayOffsetUserService` over Binder IPC. |
| `CONNECTED` | Green | Bound and ready. Displays the service status summary (e.g., `Idle (UID 2000)` or `Active display #2 — Tier 1 (Trusted Desktop + Own Focus)`). Enables **Local Preview** (and **Start on Glasses** when glasses are detected). |

#### Controls
- **Grant / Connect Shizuku:** Requests Shizuku permission if needed, otherwise binds/rebinds the `UserService`.
- **Refresh:** Re-pings the Shizuku binder and refreshes permission & service status.

#### Privileged Backend Contract (`DisplayOffsetUserService`)
- Wraps `Context` via `ShellContextWrapper` (`com.android.shell` when running as `UID 2000`; base identity when `UID 0`).
- Creates `VirtualDisplay` using **4-tier progressive flag fallback**:
  1. **Tier 1:** Trusted Desktop + Own Display Group + Own Focus + System Decorations
  2. **Tier 2:** Trusted Desktop + System Decorations (Default Display Group)
  3. **Tier 3:** Public Presentation + System Decorations (without Trusted flag)
  4. **Tier 4:** Minimal Public Presentation + Own Content Only
- Receives the app's OpenGL `Surface` over Binder (zero-copy GPU `BufferQueue`).
- Exposes `injectMotionEvent`, `injectKeyEvent`, `launchPackageOnDisplay`, and `launchHomeOnDisplay`.

---

### Section 2: Display Glasses & Virtual Desktop Control (Phone Dashboard — Card 2)

**Purpose:** Detect connected USB-C Display Glasses, configure the virtual desktop, and start/stop the offset session.

#### External Display Detection & Connection Flow (Agreed)
- **Android System Prompt:** When Display Glasses are connected over USB-C DP Alt Mode, select **`Desktop`** (recommended for independent mouse/keyboard traversal) or **`Mirror`** (never `Cancel`). Because `GlassesSessionService` launches `GlassesOutputActivity` onto `Display G` via Shizuku with `--windowingMode 1` (`WINDOWING_MODE_FULLSCREEN`), Android 17 honors fullscreen mode outside the freeform Desk container, takes over `mSystemUiControllingWindow`, and hides Display G's physical Desktop Taskbar and StatusBar completely.
- **Display Scanning:** Subscribes to `DisplayManager.DisplayListener` while `MainActivity` is active, filtering out `Display.DEFAULT_DISPLAY` (phone screen) and AndBlink's own `activeVirtualDisplayId`.
- When an external physical display is detected, displays its name, display ID, native resolution, and refresh rate in green and enables **Start on Glasses**.
- When no external display is connected, displays inline guidance (*"Plug in USB-C Display Glasses and select Desktop or Mirror on Android's prompt, or use Local Preview"*) and disables **Start on Glasses**.

#### Configuration Controls
- **Quick Aspect-Ratio Chips + More / Custom Dialog:** Replaces the flat spinner with a compact summary readout (`W × H • Ratio • DPI`) and 1-tap full-1080p-height chips that preserve your active DPI and live-resize an active session:
  - **1-tap full-height chips:** `16:9` (`1920 × 1080`), `16:10` (`1728 × 1080`), `3:2` (`1620 × 1080`), `4:3` (`1440 × 1080`), `5:4` (`1350 × 1080`)
  - **`More…` Dialog:** Custom Width (`640–3840`) & Height (`480–2160`) inputs with live aspect-ratio readout, DPI quick chips (`160` / `200` / `240`) + custom DPI (`120–480`), and 1-tap smaller presets (`1600×900`, `1280×720`, `1680×1050`, `1440×900`, `1280×800`, `1440×960`, `1200×800`, `1280×960`, `1024×768`, `1280×1024`, `960×768`).
- **Desktop UI Switch (`showSystemDecorations`):**
  - **`ON` (default):** Requests Android's Desktop Mode wallpaper, launcher, and taskbar automatically inside `VirtualDisplay V`.
  - **`OFF`:** Omits system decorations so `VirtualDisplay V` starts as a clean blank `#000000` canvas (visible inside the guide border) until an app is launched onto it via **Card 4 → Pick App…**.

#### Session Actions
- **Start on Glasses:** Starts `GlassesSessionService` (a `specialUse` Foreground Service with an ongoing status notification & quick **Stop** action) and launches `GlassesOutputActivity` onto `Display G` via Shizuku (`am start --display <G> --windowingMode 1`, `fitToViewport = false`). Because it runs in true `WINDOWING_MODE_FULLSCREEN` in an independent `taskAffinity` on Display G while the Foreground Service keeps the process unfrozen, it hides Display G's Desktop Mode Taskbar & StatusBar, has zero freeform title bar, and stays alive when switching apps or closing `MainActivity` on the phone.
- **Local Preview:** Launches `GlassesOutputActivity` on the phone's primary display with `fitToViewport = true` so the user can test Desktop Mode, OpenGL shifting, and input remapping without glasses attached.
- **Stop Virtual Display:** Stops `GlassesSessionService`, finishes `GlassesOutputActivity`, destroys the active `VirtualDisplay` via Shizuku, and resets session status to `Inactive`.

---

### Section 3: Pixel Offset, Scale, Guides & Presets (Phone Dashboard — Card 3)

**Purpose:** Provide live telemetry, visual fallback controls, mode toggles, and persistent offset presets.

#### Telemetry Display
- **Offset Readout:** Live monospace readout `X: <int> px   Y: <int> px   Scale: <int>%`.
- **Mode Flags:** Shows `Offset-Lock: ON/OFF` and `Guides: ON/OFF`.

#### Fallback Touch Controls
- **D-Pad (`↑`, `↓`, `←`, `→`):** Nudges offset by `stepPx` (default `24 px`).
- **`0,0` (Reset):** Resets `offsetX = 0`, `offsetY = 0`, `scale = 1.0`.
- **Toggle Offset-Lock:** Switches between Pass-through mode and Offset-Lock mode.
- **Toggle Guides:** Toggles the colored alignment rectangle drawn around the virtual desktop boundary on the glasses.

#### Preset Slots (`P1`–`P4`) & Floating Preset Pad
- **Default Presets:** `P1` Top-Left `(-240, -160)`, `P2` Top-Right `(+240, -160)`, `P3` Bottom-Left `(-240, +160)`, `P4` Bottom-Right `(+240, +160)`.
- **Tap `P1`–`P4`:** Immediately loads that slot's `(offsetX, offsetY, scale)`.
- **Long-Press `P1`–`P4`:** Overwrites that slot with the current `(offsetX, offsetY, scale)` and persists to `SharedPreferences`.
- **Show / Hide Floating Preset Pad (`FloatingPresetOverlay`):** Launches a compact, draggable, non-focusable (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL`) `TYPE_APPLICATION_OVERLAY` window strictly on the phone screen (`Display #0`) hosted by `GlassesSessionService`. Auto-grants `SYSTEM_ALERT_WINDOW` via Shizuku `appops` (falling back to Android's *Display over other apps* Settings screen if Shizuku is disconnected). Arranged as a 3×3 compass pad around center **`0,0`**:
  - **NW `↖ P1`**, **NE `↗ P2`**, **SW `↙ P3`**, **SE `↘ P4`** (tap to recall, long-press to save; active slot highlights live in cyan)
  - **Center `0,0`** (tap to reset offset & scale; drag to reposition)
  - **North `—`** (collapse into a 48 dp draggable pill showing the active slot/state) and **South `✕`** (dismiss pad)
  - Remembers its `(x, y)` position across sessions in `SharedPreferences`.

#### Persistence Rules
- **Persisted across app restarts:** `offsetX`, `offsetY`, `scale`, `stepPx`, `coarseStepPx`, `stickSpeedPxPerSec`, `showGuides`, `virtualWidth`, `virtualHeight`, `virtualDpi`, `showSystemDecorations`, floating preset pad `(x, y)` position, and all 4 presets.
- **Session-only (reset on restart):** `offsetLockMode` (defaults to `false`), `activeVirtualDisplayId`, `targetGlassesDisplayId`, `floatingWidgetVisible`.

---

### Section 4: Launch into Offset Desktop (Phone Dashboard — Card 4)

**Purpose:** Make it effortless to populate the virtual desktop with apps even before interacting directly with the glasses screen.

- **Desktop Home:** Runs `am start --display <virtualDisplayId> -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME` via Shizuku to bring up Android's secondary desktop launcher on the virtual display.
- **Pick App…:** Queries installed launchable apps (excluding AndBlink itself), displays an alphabetically sorted list, and launches the selected app directly onto `<virtualDisplayId>` via `am start --display <id> -n <component>`.

---

### Section 5: Glasses Output Screen (`GlassesSessionService` & `GlassesOutputActivity` / `OffsetGLRenderer`)

**Purpose:** Render the shifted desktop on the Display Glasses at minimal latency with pure-black OLED masking, bypassing Android 17 freeform window chrome and hiding Display G's Desktop Taskbar & StatusBar.

#### Output Hosts
- **Physical Display Glasses (`Display G`) → `GlassesSessionService` + `GlassesOutputActivity` (`--windowingMode 1`):**
  - Launched onto `Display G` by `GlassesSessionService` via Shizuku `am start --display <G> --windowingMode 1` (`WINDOWING_MODE_FULLSCREEN`) in its own `taskAffinity` (`com.andblink.displayoffset.glasses`), keeping it independent of `MainActivity` on Display 0.
  - Because it runs in true fullscreen mode, Android 17 makes it `mTopFullscreenOpaqueWindowState` and `mSystemUiControllingWindow` on Display G—so `WindowInsetsControllerCompat.hide(systemBars() | captionBar())` hides Display G's physical Desktop Taskbar, StatusBar, and window header completely.
  - `GlassesSessionService` (`specialUse` Foreground Service with ongoing notification + **Stop** action) keeps the process out of Android's Cached Apps Freezer / LMK while you use other apps on Display 0, and automatically tears down if Display G is unplugged (`onDisplayRemoved()`).
  - Renders 1:1 native pixels (`fitToViewport = false`) edge-to-edge over pure `#000000` black.
- **Phone Local Preview (`Display 0`) → `GlassesOutputActivity`:**
  - Immersive fullscreen `Activity` on the phone screen with `fitToViewport = true` for testing without glasses connected.

#### Rendering & Lifecycle
- On EGL surface creation, creates a `GL_TEXTURE_EXTERNAL_OES` texture wrapped in `SurfaceTexture(virtualWidth, virtualHeight)` → `Surface` and sends it to `DisplayOffsetUserService.createVirtualDisplay(...)`.
- If the EGL surface is recreated while a virtual display already exists, reattaches via `setVirtualDisplaySurface(surface)` without killing running desktop apps.
- Uses `RENDERMODE_WHEN_DIRTY`: redraws only when a new virtual desktop frame arrives (`onFrameAvailable`), when `OffsetStore` state changes, or on VSync ticks during analog-stick panning.

#### Alignment Border & Transient HUD
- **Border Guide (when `showGuides == true`):** Draws a 3 px outline around the exact edges of the virtual desktop quad—**Cyan** in Pass-through mode, **Amber** in Offset-Lock mode.
- **Transient HUD Badge:** Appears at top-center of the output screen for `1.8 s` whenever offset, scale, preset, guide, or lock state changes, then smoothly fades out so normal viewing is unobstructed.

#### Teardown
- On `onDestroy()`, stops any active VSync pan ticker, releases OpenGL textures/surfaces, destroys the `VirtualDisplay` via Shizuku, and clears active session state.

---

### Section 6: Input Routing — Physical Keyboard, Mouse/Touch & Bluetooth Controller

**Purpose:** Let the user shift the display effortlessly with physical hardware while keeping full desktop interactivity.

#### Dual-Focus Rule
Physical keyboard hotkeys and Bluetooth controller offset inputs are intercepted in **both** `GlassesOutputActivity` and `MainActivity`—so offset controls work identically regardless of which screen currently holds Android input focus.

#### Precedence Order (on `GlassesGLSurfaceView`)
1. **Offset Hotkeys & Gamepad Offset Controls** (`OffsetInputController`) — Consumed locally and applied to `OffsetStore` + immediate GL redraw. Never leaked to desktop apps.
2. **Normal Desktop Input** — All unconsumed events are forwarded into `activeVirtualDisplayId` via Shizuku `InputManagerGlobal.injectInputEvent`:
   - **Keys:** Injected directly as `KeyEvent` targeting `activeVirtualDisplayId`.
   - **Mouse / Hover / Scroll / Touch:** Coordinates remapped (`G → V`) via `InputCoordinateMapper.remapMotionEvent`.
     - Events landing in the exposed `#000000` black margin are dropped (not injected), **except** `ACTION_UP`, `ACTION_POINTER_UP`, `ACTION_CANCEL`, and `ACTION_BUTTON_RELEASE`, which are clamped and forwarded so an active drag/selection never gets stuck.

#### Physical Keyboard Bindings
| Shortcut | Action |
|---|---|
| `Ctrl + Alt + Arrow Keys` | Nudge offset by `±stepPx` (default `24 px`) |
| `Ctrl + Alt + Shift + Arrow Keys` | Coarse jump by `±coarseStepPx` (default `96 px`) |
| `Ctrl + Alt + 0` or `Ctrl + Alt + Home` | Reset offset to `(0, 0)` and scale `100%` |
| `Ctrl + Alt + 1..4` | Recall Preset 1–4 |
| `Ctrl + Alt + Shift + 1..4` | Save current offset & scale to Preset 1–4 |
| `Ctrl + Alt + [` / `]` (or `-` / `=`) | Decrease / Increase scale by `5%` |
| `Ctrl + Alt + G` | Toggle border alignment guides |
| `Ctrl + Alt + P` | Toggle **Offset-Lock** (bare Arrow keys pan directly without modifiers) |

#### Bluetooth Controller / Gamepad Bindings
| Input | Condition | Action |
|---|---|---|
| Left or Right Analog Stick | `L1` held **or** Offset-Lock ON | Smooth VSync-locked panning (`deadzone = 0.16`, quadratic response curve, `720 px/s`; hold `R1` for `2.2×` speed) |
| D-Pad / Hat Switch | `L1` held **or** Offset-Lock ON | Discrete step nudge (`stepPx`; hold `R1` for `coarseStepPx`) |
| `A` / `B` / `X` / `Y` | `L1` held **or** Offset-Lock ON | Recall Presets 1 / 2 / 3 / 4 |
| `L3` (`THUMBL`) or `Start` | `L1` held **or** Offset-Lock ON | Reset offset to `(0, 0)` and scale `100%` |
| `R3` (`THUMBR`) | `L1` held **or** Offset-Lock ON | Toggle border guides |
| `Select` / `Back` | Always | Toggle **Offset-Lock** mode |

---

## 4. Open Design Decisions to Agree On Before Next Phase

The items below are **not yet finalized**—let's align on the desired behavior for each before building further:

1. **Quick "Blink / Hide" Toggle:** Should there be a dedicated 1-button / hotkey action that instantly slides or snaps the desktop 100% off-screen (pure black/transparent glasses) and toggles right back to your previous `(offsetX, offsetY)`?
2. **Auto-Start on Glasses Connect:** *(Unplug teardown is now implemented in `GlassesSessionService`.)* When glasses are plugged in while AndBlink is open, should there be an optional **Auto-Start on Glasses Connect** toggle?
3. **Resolution Auto-Matching:** *(Quick 16:9 / 16:10 / 3:2 / 4:3 / 5:4 chips, live resize, and custom `W × H` / DPI dialog are now implemented.)* Should we also add a **"Match Glasses Native"** option (auto-reads `glasses.mode.physicalWidth × physicalHeight`)?
4. **Local Preview Exit Controls:** Should Local Preview (`GlassesOutputActivity`) include a subtle corner **Close (`✕`)** button (and/or let the system Back button close Local Preview instead of forwarding `KEYCODE_BACK` to the virtual display)?
5. **Mouse Cursor Behavior on Glasses:**
   - Currently, Android renders the system mouse cursor on the glasses display (`G`) and clicks remap accurately into `V`. Is that sufficient, or do you want an option to render a virtual cursor / hide the cursor when hovering in the black margin?
6. **Phone Screen as Trackpad / Virtual Mouse:**
   - When running on glasses without a physical mouse, do you want a **Touchpad tab/area** on the phone screen (`MainActivity`) to move the cursor and click/scroll inside the offset desktop?
7. **Configurable Tuning & Custom Hotkeys:**
   - Should we expose UI sliders/fields for `stepPx`, `coarseStepPx`, `stickSpeedPxPerSec`, preset labels, and customizable modifier keys (e.g., `Meta` vs `Ctrl+Alt`)?

*(Previously open item **Background Persistence / Notification** is now implemented via `GlassesSessionService` + fullscreen `GlassesOutputActivity`.)*

