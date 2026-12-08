# w11-slim

This branch exists so Google AI Studio's **Import from GitHub** can load the real app code.

AI Studio truncates a repository alphabetically. On `w11`, that cutoff lands inside `app/src/main/cpp`, so the import never reaches the root Gradle files, `app/src/main/java`, or `app/src/main/res`.

**This branch is for AI-assisted editing only.** It cannot build. Merge any change back into `w11`, which still has the vendored trees, prebuilt archives, and native libraries.

`w11` was not modified. This branch only deletes files from the tree.

Sizes below are apparent file bytes (not allocated disk blocks).

## Removed

| Path | Files | Size | Why |
| --- | ---: | ---: | --- |
| `app/src/main/cpp/OpenXR-SDK` | 415 | 4,292,742 (4.09 MiB) | Vendored Khronos OpenXR SDK |
| `app/src/main/cpp/virglrenderer` | 114 | 1,932,570 (1.84 MiB) | Vendored virglrenderer |
| `app/src/main/cpp/proot` | 70 | 565,799 (552.5 KiB) | Vendored PRoot |
| `app/src/main/cpp/patchelf` | 4 | 295,338 (288.4 KiB) | Vendored patchelf |
| `app/src/main/cpp/ludashix11/third_party` | 22 | 528,664 (516.3 KiB) | Vendored X11 headers and fmt |
| `app/src/main/cpp/ludashix11/tests` | 51 | 231,725 (226.3 KiB) | Native tests |
| `app/src/main/cpp/winlator/tests` | 13 | 51,566 (50.4 KiB) | Native tests |
| `app/src/test` | 58 | 145,861 (142.4 KiB) | JVM tests |
| `app/src/main/assets` | 93 | 183,095,887 (174.62 MiB) | Prebuilt Wine, Box64, driver, and component archives |
| `app/src/main/jniLibs` | 6 | 2,029,936 (1.94 MiB) | Prebuilt PulseAudio `.so` libraries |
| `app/libs/MidiSynth/MidiSynth.jar` | 1 | 345,659 (337.6 KiB) | Prebuilt jar |
| `.gitmodules` | 1 | 140 | Submodule registration |
| **Total** | **848** | **193,515,887 (184.55 MiB)** | |

Also removed: the empty gitlink `app/src/main/cpp/adrenotools` (mode 160000, commit `8483dfdaa2abf97ee89ad0e5f337e7b508550c6b`). `.gitmodules` pointed that path at `https://github.com/Pipetto-crypto/libadrenotools.git`. The submodule was not checked out.

`app/libs/MidiSynth/LICENSE.txt` is still here. It is not a binary.

### `app/src/main/assets` (whole folder)

Prebuilt Wine / Box64 / driver archives, plus the small JSON manifests that ship with them:

| Path | Files | Size |
| --- | ---: | ---: |
| `container_pattern_common.tzst` | 1 | 40,450,609 |
| `wincomponents/` | 9 | 38,154,666 |
| `graphics_driver/` | 5 | 32,648,847 |
| `ludashisteam/` | 6 | 23,905,261 |
| `dxwrapper/` | 5 | 17,619,661 |
| `proton-9.0-x86_64_container_pattern.tzst` | 1 | 8,698,674 |
| `ddrawrapper/` | 4 | 7,111,209 |
| `layers.tzst` | 1 | 4,447,187 |
| `box64/` (`box64-0.4.5.tzst`) | 1 | 3,557,029 |
| `soundfonts/` | 2 | 1,371,680 |
| `fexcore/` (`fexcore-2611.tzst`) | 1 | 1,326,084 |
| `inputcontrols/` | 44 | 1,147,176 |
| `wowbox64/` | 1 | 1,015,193 |
| `alsa.tzst` | 1 | 998,720 |
| `input_dlls.tzst` | 1 | 514,355 |
| `pulseaudio-gamenative-20260612.tzst` | 1 | 78,340 |
| JSON manifests and `cursor.png` | 7 | 51,196 |
| `system.reg.LOG1`, `system.reg.LOG2` | 2 | 0 |

### `app/src/main/jniLibs`

| File | Size |
| --- | ---: |
| `arm64-v8a/libgn_pulsecore-13.0.so` | 643,224 |
| `arm64-v8a/libgn_sndfile.so` | 476,976 |
| `arm64-v8a/libgn_pulsecommon-13.0.so` | 473,432 |
| `arm64-v8a/libgn_pulse.so` | 331,072 |
| `arm64-v8a/libgn_pulseaudio.so` | 67,040 |
| `arm64-v8a/libgn_ltdl.so` | 38,192 |

No other `.so`, `.a`, `.tzst`, `.txz`, `.tar.*`, `.zip`, `.apk`, or `.jar` files were in the tree. Both Gradle wrapper jars were kept: `gradle/wrapper/gradle-wrapper.jar` and `app/gradle/wrapper/gradle-wrapper.jar`.

No other single file over 1 MB remained outside the paths above. Nothing under `res/` was over 1 MB.

## Kept

- Every Java and Kotlin source
- All of `app/src/main/res/`
- `app/src/main/AndroidManifest.xml`
- Every Gradle file, both Gradle wrappers, `gradlew`, and `gradlew.bat`
- Every remaining `CMakeLists.txt` (root `app/src/main/cpp/CMakeLists.txt`, `ludashix11`, `wfg`, `ludashi-steam-client`, `android_sysvshm`)
- The project's own C/C++: `cpp/winlator` (including `renderer/vulkan/lsfg`), `cpp/ludashix11` `core` / `src` / `include` / `base`, `cpp/gpuusage`, `cpp/wfg`, `cpp/ludashi-steam-launcher`, `cpp/ludashi-steam-client`, `cpp/steam_optional.c`, and `cpp/xr`
