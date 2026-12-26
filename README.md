# AndBlink — Android Desktop Mode Display Offset for Display Glasses

AndBlink creates an independent Android Desktop Mode session inside a privileged `VirtualDisplay` (via **Shizuku**, no root required), shifts its pixels in real time with an **OpenGL ES** renderer onto your connected **Display Glasses**, and remaps mouse, touch, and keyboard input back into the shifted virtual desktop.

Pixels pushed off-screen are clipped cleanly and exposed borders render as pure `#000000` black (turning micro-OLED pixels completely off/transparent on birdbath & waveguide AR/display glasses).

---

## Architecture

> See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for full GitHub-rendered Mermaid pipeline, component, class, and sequence diagrams, and [docs/DESIGN_SPEC.md](docs/DESIGN_SPEC.md) for the functional specification.

```
Android Desktop Mode (VirtualDisplay V, created via Shizuku UserService)
    │  zero-copy GPU Surface / BufferQueue across Binder
    ▼
OffsetGLRenderer (OpenGL ES 2.0 GL_TEXTURE_EXTERNAL_OES)
    │  shifts quad by (offsetX, offsetY) px + optional scale over #000000 black
    ▼
GlassesSessionService (Foreground Service + ongoing notification / Stop action)
  └─ GlassesOutputActivity on Display Glasses G (Shizuku --windowingMode 1, hides Desktop Taskbar & StatusBar)
  └─ (or GlassesOutputActivity for Local Preview on Phone Display 0)
    │  captures keyboard hotkeys & Bluetooth controller inputs
    │  remaps mouse/hover/scroll/touch (G → V) via InputCoordinateMapper
    ▼
Shizuku DisplayOffsetUserService (UID 2000 shell / UID 0 root)
    └─ InputManagerGlobal.injectInputEvent(..., targetDisplayId = V)
```

### Key Components
- **`service/GlassesSessionService.kt` & `ui/GlassesOutputActivity.kt`** — `specialUse` Foreground Service with an ongoing status notification & **Stop** action that launches `GlassesOutputActivity` onto `Display G` via Shizuku (`am start --display <G> --windowingMode 1`, true fullscreen outside the Desktop Mode freeform container so Android hides Display G's Taskbar and StatusBar), and optionally hosts `FloatingPresetOverlay` on the phone screen (`Display 0`). Lives in an independent `taskAffinity` on Display G while the Foreground Service prevents Android's Cached Apps Freezer / LMK from freezing or killing the session when switching apps on the phone.
- **`ui/FloatingPresetOverlay.kt`** — Draggable, collapsible, non-focusable `TYPE_APPLICATION_OVERLAY` compass pad floating above other apps on the phone (`Display 0`): center **`0,0`** reset button surrounded by **`↖ P1`** (NW), **`↗ P2`** (NE), **`↙ P3`** (SW), and **`↘ P4`** (SE) preset buttons (tap to recall, long-press to save), plus collapse (`—`) and close (`✕`) controls.
- **`shizuku/DisplayOffsetUserService.kt` & `HiddenApiBridge.kt`** — Runs as a Shizuku `UserService` with a UID-aware `ShellContextWrapper` (`com.android.shell` for ADB UID 2000). Uses a 4-tier progressive `VirtualDisplay` flag fallback for Android 15–17, supports live `resizeVirtualDisplay`, launches `GlassesOutputActivity` in forced fullscreen (`--windowingMode 1`), auto-grants `SYSTEM_ALERT_WINDOW` via `appops`, injects `KEYCODE_HOME` directly into `V`, and launches apps via `am start --display`.
- **`gl/OffsetGLRenderer.kt`** — Zero-copy external OES `SurfaceTexture` renderer using `RENDERMODE_WHEN_DIRTY` (1-frame turnaround, minimal idle GPU usage), dynamic `SurfaceTexture` buffer resizing for live aspect-ratio switching, and a toggleable cyan/amber alignment border.
- **`model/ResolutionPreset.kt`** — Curated 16:9, 16:10, 3:2, 4:3, and 5:4 virtual display presets (quick 1-tap full-1080p-height ratio chips + "More…" dialog for smaller presets, custom W×H, and DPI).
- **`input/InputCoordinateMapper.kt`** — Single source of truth for the rendered desktop rectangle so visual pixels and injected mouse/touch clicks stay 1:1 aligned at any offset, aspect ratio, or zoom.
- **`input/OffsetInputController.kt`** — Physical keyboard hotkey and Bluetooth controller/gamepad translator (discrete stepping, quadratic-curve analog stick panning, preset recall/save, and Offset-Lock mode).
- **`ui/MainActivity.kt` & `ui/GlassesOutputActivity.kt`** — Phone companion dashboard (Shizuku status, external display detection, live resolution/aspect selector, app launcher) and Local Preview host (`Display 0`).

---

## Controls

### Phone Floating Preset Pad (Over Other Apps)
Enable **Show Floating Preset Pad** in Card 3 to float a compact, non-focusable 5-button compass pad above any other phone app:
- **Center `0,0`:** Reset offset to `(0, 0)` and `100%` scale (also acts as a drag handle)
- **Corners `↖ P1` / `↗ P2` / `↙ P3` / `↘ P4`:** Tap to recall Preset 1–4; long-press to save the current offset to that slot
- **`—` (Top) / `✕` (Bottom):** Collapse to a 48 dp draggable pill (showing active preset/reset) or close the pad

### Physical Keyboard Hotkeys
| Shortcut | Action |
|---|---|
| `Ctrl + Alt + Space` or `Ctrl + Alt + B` | **Emulate Blink (Iteration 0):** snap offset to closest integer pixel via 3DoF IMU (VITURE Pro 2 USB or Phone IMU) |
| `Space` *(when Offset-Lock is ON)* | 1-key Emulate Blink (3DoF snap) |
| `Ctrl + Alt + D` | Toggle **Blink Center Dot** (preview where the screen centers on a blink) |
| `Ctrl + Alt + Shift + 0` | Recenter 3DoF IMU anchor at current offset |
| `Ctrl + Alt + Arrow Keys` | Nudge desktop ±24 px |
| `Ctrl + Alt + Shift + Arrow Keys` | Coarse jump ±96 px |
| `Ctrl + Alt + 0` or `Ctrl + Alt + Home` | Reset offset to `(0, 0)`, `100%` scale, and recenter 3DoF IMU |
| `Ctrl + Alt + 1..4` | Recall saved offset preset 1–4 |
| `Ctrl + Alt + Shift + 1..4` | Save current offset to preset 1–4 |
| `Ctrl + Alt + [` / `]` | Scale −5% / +5% |
| `Ctrl + Alt + G` | Toggle border alignment guides |
| `Ctrl + Alt + P` | Toggle **Offset-Lock** (bare arrows pan directly) |

### Bluetooth Gamepad / Controller
| Input | Action |
|---|---|
| Hold `L1` + Left/Right Analog Stick | Smooth continuous panning (hold `R1` for 2.2× speed) |
| Hold `L1` + D-Pad | Discrete pixel nudge (hold `R1` for coarse step) |
| Hold `L1` + `A / B / X / Y` | Recall presets 1 / 2 / 3 / 4 |
| Hold `L1` + `L3` or `Start` | Reset offset to `(0, 0)` |
| `Select` / `Back` | Toggle **Offset-Lock** (sticks/D-pad pan without holding `L1`) |

---

## Phone Setup (Android 15–17, No Root)

1. **Install & start Shizuku** (via Wireless Debugging in Android Developer Options, or over USB using the command shown in the Shizuku app):
   ```powershell
   # Portable USB start command for Shizuku v13.5+ (resolves the randomized /data/app path automatically)
   adb shell sh -c '"$(dirname "$(pm path moe.shizuku.privileged.api | sed s/package://)")/lib/arm64/libshizuku.so"'
   ```
2. In **Developer Options** on the phone, enable:
   - *Enable freeform windows on secondary display* (if present)
   - *Force desktop mode* / *Enable desktop experience features* (on Android 16/17)
3. Build and install AndBlink:
   ```powershell
   .\gradlew.bat assembleDebug
   adb install -r app\build\outputs\apk\debug\app-debug.apk
   ```
4. Open **AndBlink Display Offset**, tap **Grant / Connect Shizuku**, and plug in your USB-C Display Glasses (or tap **Local Preview** to test directly on the phone screen first).
5. Tap **Start on Glasses**, then use keyboard hotkeys, a paired Bluetooth controller, or the **Pick App…** launcher on your phone to open apps inside the offset desktop.

---

## Building & Testing

### GitHub Actions CI & ADB Install Script
Every push to `master` runs unit tests (`testDebugUnitTest`) and builds `AndBlink-debug-apk` via [.github/workflows/android-ci.yml](.github/workflows/android-ci.yml). To download and install the latest successful CI APK onto your phone over Wireless ADB:

```bash
./scripts/install-latest.sh -c <PHONE_IP>:<CONNECT_PORT> --launch
```

Optional repository secrets (`DEBUG_KEYSTORE_BASE64`, `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`) can be set on GitHub to keep a consistent debug signing key across CI builds; otherwise `install-latest.sh` automatically handles signature changes by reinstalling cleanly.

### Local Gradle Build
```powershell
# Run unit tests (coordinate math + hotkey/controller translation)
.\gradlew.bat testDebugUnitTest

# Build debug APK
.\gradlew.bat assembleDebug
```

> **Note on DRM / Protected Video:** Because Android enforces `FLAG_SECURE` on virtual display buffers, DRM-protected streaming apps (Netflix, Disney+, etc.) will render black inside any software `VirtualDisplay`. Normal desktop apps, browsers, terminals, productivity apps, and games work normally.

