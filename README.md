<br>

<div align="center">

<img src="docs/logo.svg" alt="Epinephro logo" width="180">

# Epinephro

**Run Android games on custom Vulkan drivers, with upscalers, shaders and frame generation, no root needed.**

<sub>Adreno GPUs · Vulkan · arm64 · Android</sub>

</div>

> ⚠️ This app was written by an AI assistant under one person's direction. Expect rough edges, and features that may only work on some phones.

<br>

---

> [!WARNING]
> **Be careful with online games.** Games run inside Epinephro, not as a normal Play Store install, and they are modified at runtime (a different graphics driver, the layers that add upscalers, shaders and frame generation, spoofed device details). Online and multiplayer games, and anything with anti-cheat, Play Integrity or licence checks, may fail to connect, refuse to start, or **flag the account and ban it**. Don't use an account you can't afford to lose. Offline and single-player games are not affected.

## ✨ What it does

Epinephro is an Android app that loads other Android games inside its own process and runs them on a **custom Vulkan driver** (such as Mesa's Turnip, or a newer Adreno driver package) instead of the one that came with your phone. It needs no root. It uses [libadrenotools](https://github.com/bylaws/libadrenotools) to swap the driver in.

Because the app sits between the game and the GPU, it can also do things the game never asked for:

| | Feature |
|---|---|
| 🧩 | **Custom drivers**: load a newer or different Vulkan driver per game, downloaded from GitHub inside the app or imported from a file |
| 🔍 | **Upscalers**: render the game at a lower resolution and scale it up with **SGSR 1**, **SGSR Quality**, **FSR 1**, **MWSR**, **EGSR**, **EGSR-CAS**, or the cheap **Smooth Bilinear**, **Bicubic** and **Bicubic Sharp** |
| 🎨 | **EpiShaders**: ReShade-style effects (sharpening, anti-aliasing, colour, bloom, CRT and more) on top of any game |
| 🌫️ | **Depth effects** (experimental): ambient occlusion, colour bounce, haze and fog that use the game's own depth buffer |
| ⏩ | **Frame generation**: in-between frames for the game's own, with the built-in Win-FG or ZeroFG engine or, if you import your own `Lossless.dll`, Lossless Scaling's |
| 🔺 | **OpenGL ES via ANGLE** (experimental): run OpenGL ES games by translating them to Vulkan, through our layer and your custom driver |
| 🎮 | **Virtual Xbox 360 controller**: on-screen sticks and buttons with a layout editor |
| 🎥 | **Performance overlay and screen recorder** (recorder experimental): FPS, load and temperatures on screen, and video recording with optional game sound |
| 🖌️ | **Appearance**: light, dark or system theme, with a choice of accent colours |
| 🛠️ | **Compatibility tools**: GPU and device spoofing, file redirects, asset-pack handling, per-game settings, logs |

**Status:** experimental. Needs Android 10 or newer. It has been tried on one phone (Adreno 619, Android 13) and mostly with one game. Other phones and games may not work. You need your own legitimate copies of any game; none are included. The game should be installed on your phone,just importing it in the app without having it on your phone MIGHT make it crash.

---

## ⚙️ How each feature works

### Loading a game

Imported games are not installed as separate apps. The importer unpacks the game's APK (or split APKs, or an XAPK with data) into the app's own storage. At launch, a second process of the app (`:guest`) loads the game's native libraries and Java code through its own class loader and impersonates the game's package, so the game believes it runs normally.

- **Asset packs and data:** requests for the game's Play Asset Delivery packs are answered from the local files; `Android/data` and `Android/obb` paths are redirected to folders inside the app.
- **Vulkan redirect:** every `libvulkan.so` reference in the game's libraries is renamed to `libvkshim.so`, our own layer. From then on every Vulkan call the game makes passes through it.
- **Import report:** after importing, you get a short report of the game's libraries and whether they use Vulkan or only OpenGL ES.

- **Closer to a real install:** the game's own services run through a pool of stub services in the game process (each creates the game's service, gives it the game's context and forwards every call); the game's activities start through a proxy that matches the orientation in the game's manifest (landscape, portrait or sensor); the game gets its own files, cache, databases, preferences and external folders (toggle \"Game's own storage folders\", on by default; turn it off if a game no longer sees saves it kept before); common runtime permissions (camera, microphone, notifications, location, Bluetooth, media) are declared so a game's request gets the normal Android prompt; the installer is reported as Google Play; memory and configuration callbacks reach the game's Application; Google Play Services and the Play Store are reported as not installed and the game's manifest content providers (Firebase, androidx.startup, ad and analytics libraries) are started like Android does (toggle \"Google service stubs + startup providers\").

### Custom Vulkan drivers

`libvkshim.so` forwards the game's Vulkan calls to the real loader, and libadrenotools makes that loader open the driver you picked instead of the system one. Drivers can be imported and chosen per game. If something goes wrong, there is a switch back to the system driver.

### OpenGL ES via ANGLE (experimental)

Games that use OpenGL ES never touch Vulkan, so none of the above would apply. With the per-game **OpenGL ES via ANGLE** switch on, the game's GL/EGL libraries are renamed to a bundled copy of [ANGLE](https://chromium.googlesource.com/angle/angle), which translates OpenGL ES to Vulkan and is itself pointed at our Vulkan layer. The game then runs on the custom driver, and upscalers and shaders can work on it. The first start after switching rewrites the game's libraries from its stored APKs. Prebuilt ANGLE binaries come from [abnormalmaps/build-angle](https://github.com/abnormalmaps/build-angle).

### Engines and what to expect

On import the app names the engine from the game's libraries (the Game page shows it, the import report has an `Engine:` line) and picks how to start the game. Everything below the first row has **not been tested on a phone yet**; the paths exist, the results are unknown.

| Engine | How it starts | Draws with | Notes |
|---|---|---|---|
| Native engines with a `NativeActivity` (own engines such as RDR, Unreal, Defold) | the game's own activity | Vulkan or OpenGL ES | the path used for RDR |
| Unity (classic Activity entry) | the game's own launcher activity, so its Application class, Firebase and other startup providers run (modes 3 and 4 of the launch dialog use the older launcher, where the app creates the Unity player itself) | Vulkan or OpenGL ES | Subway Surfers crashed on the older launcher: Firebase found no messaging component |
| Unity 6 / 2023 with the GameActivity entry | the game's own activity (not the Unity player path) | Vulkan or OpenGL ES | detected by the activity's `lib_name` setting |
| Cocos2d-x, Cocos Creator, libGDX, SDL, GameMaker, Solar2D, Godot, Mono/MonoGame, others with a plain Java activity | the manifest's launcher activity, run as it is | mostly OpenGL ES (Godot and some SDL games: Vulkan) | before this, such games ended at "no supported launcher" |

OpenGL ES games draw through the system's own driver unless **OpenGL ES via ANGLE** is on, which is what the upscalers and EpiShaders need. Games that only ship 32-bit libraries are refused with a message, because the app runs games as 64-bit. Games that need Play licence or integrity checks are not supported and the app does not work around them.

### Resolution and upscalers

The game is told its screen is smaller than it really is (the **Resolution** setting). It renders into private images at that size. When the game presents a frame, the layer creates a real swapchain at the screen's full size and runs a small shader pass that scales the game's image up into it.

- **SGSR 1** (Snapdragon Game Super Resolution): a single-pass upscaler. Flat areas are scaled cheaply; where it detects an edge it does a more careful directional filter. It is the lighter of the two.
- **Variable-rate shading (experimental)**: when the GPU driver supports `VK_KHR_fragment_shading_rate`, the shim recognises the game's transparent effect pipelines (blending on, depth test on, depth write off, one sample) when they are created and gives them a coarser fragment size (2x1 or 2x2) through the pipeline's static state, so smoke, fog and glow draw cost less and nothing is hooked while the game records. UI and post-processing keep full rate. The Guest log prints `vrs:` lines with what the driver supports, whether it is on, and how many pipelines were made coarse. Not tested on a phone yet; whether Turnip and Qualcomm's driver offer it is unknown.
- **Guest log file**: the app creates `Epinephro/logs/` on the phone's storage (it asks for storage access once) and keeps the newest guest log in `latestguestlog.txt` there, overwritten each time. It is saved 30 s after a game starts, every 2 minutes, when the game is paused or left, when the app is opened after a run, and when *Guest log* is tapped. Each game also keeps its own copy in `Epinephro/logs/games/`, and its *Diagnostics* page sets how much is logged: **Light** (the default: Epinephro writes nothing but the launch line and errors), **Normal**, or **Detailed** (deep tracing for bug reports).
- **Frame pacing**: a frame limiter that releases frames on an even, absolute timeline (sleep, then a short spin) at 24 to 120 fps, so a game that can hold 40 fps on a 120 Hz screen shows even frames instead of judder. Every 5 s the Guest log prints `pace:` lines with the average and worst frame time and the number of missed slots. With frame generation it limits the game's real frame rate. Not tested on a phone yet.
- **Test upscaler GPU cost** (Settings, Graphics): times every upscaler on this phone's GPU without starting a game. It opens the system driver or the selected custom driver, runs each upscaler's real shader over a screen-sized target with GPU timestamps, and shows the milliseconds a pass costs (bilinear, SGSR, SGSR Quality, FSR 1 EASU + RCAS, MWSR, EGSR, the HDR10 pass) and what share of a 60 fps frame that is. Pick the game resolution as a share of the screen (77 / 67 / 59 / 50 %). It measures the shader alone on a synthetic scene, so use it to compare upscalers and drivers, not as a game's frame time.
- **Performance overlay (FusionHUD)**: the in-game overlay is [FusionHUD](https://github.com/The412Banner/FusionHUD) by The412Banner, used under its GPL-3.0 licence with the additional §7(b) attribution term (the credit is also in the app, under Credits). Five sizes (Full, Tiles, Pill, Minimal, Mega): tap the card to cycle them, drag to move it, long-press to lock it. It shows FPS with a frame-time graph and 1% / 0.1% / 0.01% lows, GPU and CPU load, clocks and temperatures, VRAM, RAM, battery and power, and more in Mega. Frame times are real: the Vulkan layer stamps every presented frame. Anything the phone does not let apps read is left out. Its source is in `app/src/main/java/com/winlator/star/` (one change, `FpsCounter.tickAt`, marked in the file).
- **HDR10 output (experimental)**: on a screen that reports HDR10, a game that asks for an HDR colour space itself is passed through untouched (no extra pass; the Guest log says `hdr: the game outputs HDR itself`). For any other game the shim presents a 10-bit HDR10 (BT.2020, PQ) swapchain and runs one light extra pass (a lookup table instead of `pow()`, within 0.7 of a 10-bit step of the exact curve) that expands the SDR picture: highlights are pushed towards the screen's peak brightness, dark and mid tones stay put, colours move to the wide gamut, and a small dither hides banding. That conversion works on any game, but it is an inverse tone map, not the game's own HDR. Settings: paper white (how bright SDR white becomes) and highlight boost. With no upscaler it is the only pass (it also does the scaling); with an upscaler it adds one full-screen pass. EpiShaders effects are off while HDR is on. The Guest log shows `hdr:` lines (surface formats seen, and `hdr: on` or why not). Not tested on a phone yet.
- **GPU command trace (experimental)**: records what the GPU driver asks the kernel to do (allocation flags, submission sizes, and copies of the command buffers for a window of submissions) into `Android/data/<app>/files/kgsltrace`. Run the same scene once with Turnip and once with the stock Qualcomm driver (Diagnostics above Light), then `python3 tools/kgsl-analyze.py <folder>` prints draw/marker counts so the two can be compared (tiled vs direct rendering, etc.). It only observes. Not tested on a phone yet.
- **TAA (experimental)**: temporal anti-aliasing for Vulkan games, off by default. The scene's passes are jittered by a fraction of a pixel, motion is found from the pictures (**Fast**: one vector per 16x16 block; **Better**: a coarse-to-fine search with one per 8x8 block, at a higher GPU cost), and each frame is blended into a history with the old colour held to what the new frame allows. It runs before the upscaler. It has no motion vectors from the game, so expect some ghosting or softness.
- **EGSR (Epinephro Game Super Resolution)**: Epinephro's own upscaler (earlier called EpiSR 2; the first EpiSR and the five-tap Lite experiment were dropped). A one-gather edge gate keeps flat pixels at one bilinear read; edge pixels get a separable Catmull-Rom over the 12 gathered texels (per-axis weights computed once) plus a soft-limited sharpening against the bilinear read, and a LumaSharpen-style detail sharpening (4 bilinear reads, faded out on edges) so grass and ground get crisp too. No edge-direction kernels, so it does far less ALU work than SGSR Quality. Developed against RDR screenshots in an offline lab; not measured on a phone yet.
- **EGSR-CAS**: runs at the screen's own size too (no resolution override needed; it then just sharpens). The same EGSR with its LumaSharpen texture pass swapped for AMD FidelityFX CAS (MIT): 4 reads one output pixel away, adaptive lobe, skipped on flat pixels and faded on edges. Kept next to normal EGSR; strength under "CAS strength (EGSR-CAS)" (default 40 %, 0 % skips the reads). The cost test lists both plus "EGSR, sharpening off" so the sharpening's cost can be read off directly.
- **Cheap upscalers** (Smooth Bilinear, Bicubic, Bicubic Sharp): for phones where the bigger ones cost too much. *Smooth Bilinear* is one bilinear fetch (the cost of a plain scale) with the blend between texels eased by a smoothstep: no diamond pattern, a little crisper. *Bicubic* is a Catmull-Rom cubic built from five bilinear fetches (the two middle texels of each row and column blend in one fetch; the corners are dropped), and *Bicubic Sharp* is the same with tension -0.75. Lab, six GTA V / RDR frames shrunk by area to 2/3 and 1/2 and scaled back, against bilinear: Smooth +0.1 / +0.45 dB; Bicubic +1.9 / +1.8 dB; Bicubic Sharp +2.7 / +2.1 dB, with ringing far below FSR 1 + RCAS. On the same frames at 2/3, Bicubic Sharp lands at 38.9 dB against EGSR 39.4, MWSR 38.0, FSR 1 + RCAS 36.7 and SGSR 36.5. Area-shrunk frames suit cubic filters, so a game that renders aliased low-resolution images will gain less. Settings > Test upscaler GPU cost lists their cost next to the others. Not tested on a phone yet.
- **MWSR** (MoonlightWeb Super Resolution): a single pass that decides per 2x2 pixel quad; a flat quad keeps one bilinear read, an edge gets a sharpened cubic plus detail measured across the edge, with a small deliberate overshoot. Its sharpness follows the scale factor by the fitted law in its README. Not measured on a phone yet.
- **SGSR Quality**: the same single pass and inputs as SGSR 1, but with Qualcomm's edge-direction shader, which stretches the filter along the local edge so diagonal edges come out cleaner. It costs somewhat more GPU time than SGSR 1; it is not measured on a phone yet.
- **FSR 1** (AMD FidelityFX): two passes. **EASU** scales the picture with an edge-adaptive filter into a full-size image, then **RCAS** sharpens it. RCAS strength is a slider; at 0 % the RCAS pass is skipped entirely, which saves a full-screen pass.
- **Stretch to fit** (off by default): off keeps the picture's shape, with black bars if needed; on fills the screen.
- **Steady resolution:** some games lower their resolution on their own when busy. This setting stops that.

### Frame generation

The generator is the algorithm of Lossless Scaling's frame generation (LSFG), ported to run here through the work of [lsfg-vk](https://github.com/PancakeTAS/lsfg-vk). The shaders it needs are read from a `Lossless.dll` you provide (this app does not include it). Each game frame is copied, the generator creates an in-between frame, and both go through the same upscaling chain and are presented one after the other. A **Check Lossless.dll** button tests that the shaders compile on your phone. Quality and the optical-flow scale are adjustable.

**Win-FG** is the built-in alternative: an optical-flow frame generator written from published algorithms, with nothing to import. Choose it under *Frame generation engine*; it has its own *Win-FG settings* (method, flow detail, camera-motion correction and an optional HUD box), separate from the Lossless Scaling ones. An *Automatic UI lock* (on by default) copies every pixel that is identical in both real frames, so HUD, text and icons are never warped by the flow. It runs the same way (copy the frame, generate, present both), so the notes above about GPU cost and delay apply to it too.

**ZeroFG** is the other built-in engine, from [ZeroFGLabs](https://github.com/ZeroFGLabs/ZeroFG). Its *ZeroFG settings* are a multiplier (2x, 3x or 4x), a cap on the game's own frame rate, and automatic or compatibility shaders. It needs a driver with Vulkan 1.3; where there is none, the game shows its normal frames and the guest log says why. 3x and 4x need a fast phone and a high refresh screen. At the Normal diagnostics level the guest log reports how long a generated frame takes.

**Even frame pacing** (on by default, all three engines): the generated frames and the game's own are presented from a thread of their own, spread over the game's frame time, instead of back to back on the game's thread. A game that chains extra information to its present is shown the old way. Turn it off if a game freezes or crashes with frame generation.

### Virtual Xbox 360 controller

- **Overlay:** a transparent window of its own, drawn above the game. While it is on, touches go to the controller instead of the game.
- **Looks like a real pad:** the app registers a made-up Xbox 360 input device with Android and sends button, stick, trigger and D-pad events with the matching codes.
- **Native-input games:** games that read input straight from the system input queue in native code never see Java events. For those, the app hooks the game's input functions and hands out its own events, waking the game's input loop as a real event would.
- **Editor:** move, resize and hide every control; grid snapping; the editor bar can be dragged. Opacity and a vibration-on-press option are in the settings.

### GPU, CPU and device spoofing

Games sometimes check what hardware they run on. The app can report a different GPU name and ID, SoC and device model (for example, a flagship phone) to the game. The real GPU is still used for rendering.

### Everything else

- **Per-game settings:** every setting can be set for one game only.
- **File manager:** browse the app's game folders and the game data.
- **Override files (per game):** in a game's settings, *Override files* has a switch (off by default) with an Import button beside it (system file picker, several files at once) and the list of imported files below. With the switch on, every start first looks through the game's folders (its files, OBB and data) for files with the same name as an imported one and replaces them, before the game loads anything. Files that are already identical are skipped, names that aren't found are noted in the Guest log (`overrides:` lines). Originals are kept: a file is moved aside (a rename, instant even for a big OBB) before it is replaced, and moved back when the switch is turned off, at the next start, or when its replacement is removed from the list.
- **Screen recorder (experimental):** switch it on in a game's settings (or the defaults) and a separate notification, with Start and Stop, appears while the game runs. The Vulkan layer copies each frame the game presents (after the upscaler and effects) on the GPU into the input surface of the phone's hardware video encoder (HEVC by default, H.264 or AV1 on request), so the game's CPU time is untouched and our overlays and notifications are never in the video. Size (same as the game, 1080p, 720p, 480p), frame rate (30 or 60), quality and format are settings. Files go to `Epinephro/Screenrecords` on the phone's storage. *Record game sound* adds the game's audio; Android asks for permission the first time, and the microphone is not recorded. Games that draw with OpenGL ES need ANGLE on (they then go through the same layer). A recording that is cut off by a crash is not saved; the encoder drops frames instead of ever making the game wait.
- **Focus guard** (always on): keeps a game running when the notification shade opens.
- **App crash report:** if Epinephro itself closes, the next start writes why to `Epinephro/logs/latestappcrash.txt`.
- **Update check:** when the app starts it asks GitHub whether there is a newer release, and if there is, offers to open its release page. It can be turned off under *Tools and logs*.
- **Licences:** the licence texts of everything bundled can be read inside the app.
- **Diagnostics:** each game has a logging level (Light, Normal or Detailed) and keeps its own last guest log.
- **Guest log:** a one-tap log of the game's run, which makes debugging possible.

---

### Depth effects (experimental)

A game already works out how far away each pixel is. **Depth capture** (experimental) keeps a copy of that each frame and hands it to four effects, which turn it on by themselves:

- **SSAO**: darkens creases, corners and places where things touch.
- **Colour-bounce GI**: a cheap stand-in for global illumination, not ray traced.
- **Aerial perspective haze**: fades far scenery toward the colour of the sky.
- **Depth fog with god rays**: fog that thickens with distance, with light shafts.

Copying depth costs memory bandwidth (there is a half-size option), and it does not work if the game's depth is multisampled (MSAA). Results vary a lot between games, and noise or odd shading is possible.

---

## 🎨 How EpiShaders works

EpiShaders runs **ReShade FX** effects on top of the game's picture. It does not use ReShade itself. It has its own small engine, written for this app.

```mermaid
flowchart LR
    G[Game] --> S[Vulkan layer]
    S --> U[SGSR / FSR upscaler]
    U --> E[EpiShaders effects]
    E --> D[Screen]
```

1. **Compiling:** the effects ship as `.fx` source files. On the phone, the ReShade FX compiler (the open-source `reshadefx` library) turns each effect into SPIR-V, the format Vulkan shaders use. Nothing is precompiled.
2. **The effect list:** the app asks the compiler for each effect's settings (its `uniform` values: sliders, toggles, colour pickers). The settings page shows them under the effect's toggle when it is on, with the effect's own default values.
3. **The preset:** your choices are written to a small preset file when the game starts, and passed to the engine along with the list of enabled effects, in a fixed order: sharpening and anti-aliasing first, then colour, then bloom and vignette, with CRT effects last.
4. **Running:** after the upscaler has produced the final-size picture, each effect runs as one or more full-screen passes. The picture is passed between two or three working images (ping-pong) so that an effect can read what the last one wrote. The last pass writes into the screen's image.
5. **Direct mode:** when the game's picture is already the size of the screen (no upscaling, no black bars), the first effect reads the game's own image and the last one writes the screen image, which saves a whole full-screen copy.
6. **Dynamic values:** values such as time and the frame counter go into a small buffer that is updated every frame.
7. **Colour handling:** effects read and write the picture as it is (gamma encoded), without converting to and from linear colour on the way. Textures loaded from files, such as LUT images, are still read as authors expect.
8. **Adreno friendly:** your settings are compiled into each shader as constants (like ReShade's performance mode), so the GPU compiler can drop unused branches and unroll loops; the log says how many settings were baked in per effect (`LAS_EPIFX_BAKE=0` switches it off, and an effect that fails to build this way is retried with live settings). Working textures are plain colour images unless they really need an sRGB view or mip levels, which lets Adreno keep its lossless framebuffer compression.
9. **Timing:** every 600 frames the log lists the GPU time each effect used, so you can see what is expensive.

**Included effects:** LumaSharpen, AMD CAS, FXAA, SMAA, Fake HDR, Vibrance, Tonemap, Levels, Curves, Lift/Gamma/Gain, Colour Matrix, Technicolor, DPX, Sepia, Monochrome, LUT, Bloom, MagicBloom, Vignette, Cartoon, and the RetroArch CRT shaders (zfast, Easymode, Lottes, Lottes 2, Geom, cgwg, Aperture, Caligari, Hyllian, Pi).

---

## 🙏 Credits

This project stands on other people's work. Each file keeps its own licence header.

**Driver loading**
- [ANGLE](https://chromium.googlesource.com/angle/angle) by The ANGLE Project authors / Google (BSD-3-Clause), prebuilt by [abnormalmaps](https://github.com/abnormalmaps/build-angle)
- [libadrenotools](https://github.com/bylaws/libadrenotools) by bylaws (loads custom Vulkan drivers without root)
- [Mesa / Turnip](https://docs.mesa3d.org/drivers/freedreno.html) and the freedreno developers (the open-source Adreno Vulkan driver)
- [StevenMXZ](https://github.com/StevenMXZ/Adreno-Tools-Drivers), [K11MCH1 (KIMCHI)](https://github.com/K11MCH1/AdrenoToolsDrivers) and [AlexSanz0902 (Turnip 865z)](https://github.com/AlexSanz0902/turnip-sd865-z), whose driver releases the in-app downloader offers

**Upscalers**
- [Snapdragon Game Super Resolution](https://github.com/SnapdragonGameStudios/snapdragon-gsr) by Qualcomm Innovation Center (BSD-3-Clause)
- [MWSR](https://github.com/linckosz/moonlight-web/tree/main/mwsr) (MoonlightWeb Super Resolution) by Bruno Martin (MIT), ported to Vulkan GLSL
- [FidelityFX FSR 1](https://github.com/GPUOpen-Effects/FidelityFX-FSR) by AMD (MIT)
- FXAA 3.11 by Timothy Lottes (NVIDIA), through [Rendu](https://github.com/kosua20/Rendu) by Simon Rodriguez (MIT)

**Frame generation**
- **Lossless Scaling** by THS, whose frame-generation algorithm this builds on
- [Win-FG](https://github.com/The412Banner/win-fg) by The412Banner (MIT), the built-in frame generation engine; its optical flow follows AMD's FidelityFX FSR 3 (MIT)
- [ZeroFG](https://github.com/ZeroFGLabs/ZeroFG) by hy300leosquizz and contributors (Apache-2.0), the other built-in frame generation engine
- [lsfg-vk](https://github.com/PancakeTAS/lsfg-vk) by PancakeTAS and contributors (MIT), plus its bundled libraries (volk, pe-parse, dxbc)

**EpiShaders**
- [ReShade](https://reshade.me) and the `reshadefx` compiler by Patrick "crosire" Mours (BSD-3-Clause)
- The ReShade / SweetFX effect collections and their authors: Christian Cann Schuldt Jensen aka CeeJay.dk (LumaSharpen, Vibrance, Tonemap and more), Gilcher Pascal aka Marty McFly (Bloom), luluco250 (MagicBloom), and everyone credited in each `.fx` header
- AMD FidelityFX CAS (MIT), with its ReShade port by SLSNe and later improvements by Marty McFly, Lord of Lunacy, OopyDoopy and CeeJay.dk
- SMAA by Jorge Jimenez, Jose I. Echevarria, Belen Masia, Fernando Navarro and Diego Gutierrez
- The [RetroArch](https://www.retroarch.com) CRT shaders, as ported to ReShade FX in the RSRetroArch collection: Timothy Lottes (Lottes, Lottes 2), cgwg, Themaister and DOLLS (Geom, cgwg), EasyMode (Easymode, Aperture), caligari with a port by Hyllian (Caligari), Hyllian (Hyllian), davej (CRT-Pi), Greg Hogan aka SoltanGris42 (zfast_crt)
- [stb_image](https://github.com/nothings/stb) by Sean Barrett (public domain), [SPIRV-Headers](https://github.com/KhronosGroup/SPIRV-Headers) and the Vulkan headers by The Khronos Group, [glslang](https://github.com/KhronosGroup/glslang) for compiling the built-in shaders

**Inspiration**
- [Winlator](https://github.com/brunodev85/winlator), for the idea of an on-screen controller with a layout editor

**People and tools**
- Directed and tested by **Freecranegami**
- Written with **Claude** by Anthropic

---

## ⚖️ Licences

Epinephro's own code is free software under the **[GNU General Public License v3.0](LICENSE)**. You can use, study, change and share it, and if you distribute a modified version you must do so under the same licence and make its source available.

Third-party code keeps its own licence, and each file keeps its header. Everything bundled is compatible with the GPL-3.0:

| Licence | What |
|---|---|
| BSD-3-Clause | ANGLE (not bundled in the source, fetched at build time), Snapdragon Game Super Resolution, ReShade and the `reshadefx` compiler |
| Apache-2.0 | ZeroFG (offered as Apache-2.0 or GPL-2.0-or-later; used under Apache-2.0) |
| MIT | FidelityFX FSR 1 and CAS, Win-FG, lsfg-vk and its framegen code, volk, pe-parse, Rendu (FXAA), several SweetFX / ReShade effects |
| zlib | the dxbc code that lsfg-vk bundles (from DXVK) |
| Public domain | stb_image |
| Khronos licences | SPIRV-Headers and the Vulkan headers |
| GPL-2.0-or-later (or "GPL", no version given) | the bundled CRT shaders Geom, cgwg, Caligari, CRT-Pi, zfast_crt, Easymode and Aperture. A "later version" or an unspecified version can be used under the GPL-3.0, which is why they can ship inside a GPL-3.0 app |

Epinephro ships no Vulkan driver. Drivers you download or import yourself and the games are **not** part of Epinephro and are not covered by this licence. Turnip is part of [Mesa](https://docs.mesa3d.org/license.html) (MIT); Qualcomm's driver is Qualcomm's proprietary software and comes from the driver package you choose, not from this repository.

## ⚖️ Disclaimer

Epinephro is not affiliated with Qualcomm, AMD, NVIDIA, Rockstar, Netflix, THS (Lossless Scaling) or any game publisher. Bring your own legitimately obtained games and your own `Lossless.dll`. It does not bypass any licence or Google Play checks. Use it at your own risk: it modifies how games talk to your GPU and may crash them or your phone's graphics stack.
