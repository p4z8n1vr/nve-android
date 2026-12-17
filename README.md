# NVE Android

NVE Android patches copies of GTA V Fuzzy archives with a user-provided NaturalVision Evolved Classic OIV. The current version is `0.1.0-dev` for ARM64 devices running Android 11 or later. Lite and Full/Main are outside the current scope.

The app runs offline. Supply your own installer, original game archives and compatible game library. Keep a backup of the originals before installing any output.

## Patch Classic

1. Grant **All files access** and open the app to initialize `/storage/emulated/0/NVE-Android/`.
2. Place exactly one Classic `.oiv` in that directory. Copy the ARM64 game library to `lib/libgtav.so`. The app reads the library as data and verifies the required NG blocks. Different builds can work if those blocks match.
3. Refresh the archive list. Copy each original RPF into `input/` using the displayed relative path, for example `input/update/update.rpf`. The installer determines the list.
4. Move previous results out of `output/`. Leave enough room for the extracted assets, temporary archives and final output. The app replaces its own generated `mod/` directory on subsequent runs.
5. Enable **Allow raw PC RSC7 import** for Classic resources. This experimental option copies PC resources without platform conversion. Leave **Register exported DLCs in dlclist.xml** enabled to register the packs automatically.
6. Start patching. Wait for `output/SUCCESS.txt` before installing anything. If `INCOMPLETE.txt` remains or the run fails, inspect `output/patch.log` if available and move the incomplete output aside.

## Install the results

Copy the patched archives from `output/` to the corresponding game paths. Copy each exported pack directory from `output/dlcpacks/` into the game's `update/android/dlcpacks/` directory, keeping any unrelated packs. Registration only edits the DLC list. If disabled, register the packs manually.

A successful run confirms archive checks. Test in game before discarding backups. Restore the original archives and remove the added packs to roll back.

## Compatibility

- The OIV mapper translates `x64` to `android` and `x64e.rpf` to `androide.rpf`. The patcher handles nested archives and exports external DLC packs separately.
- Editable RPF7 archives support OPEN, unencrypted and compatible NG tables. Edited NG tables are written OPEN. AES editing is unsupported. An embedded archive copied as a whole can still contain platform-specific data.
- Weather and weapon component updates preserve native definitions while applying compatible values. DLC registration can read supported encrypted and plain `dlclist.xml` entries.
- ZIP64 installer support does not lift the individual RPF size limit of just under 4 GiB. PC runtime plugins and ReShade are outside the patch workflow.

## Build

Use JDK 27 with the Gradle wrapper. Install Android SDK 37.2, Build Tools 37.0.0, NDK 30.0.16248370 and CMake 4.1.2. Set `sdk.dir` in `local.properties` if needed.

```sh
./gradlew assembleDebug assembleRelease
```

APKs are under `app/build/outputs/apk/`. Both variants build `libnve.so` for `arm64-v8a` with C++23, `-O3` and full LTO. Debug retains symbols. Release saves an unstripped copy under the CMake build directory's `symbols/` folder before stripping.

Kotlin manages the UI, Android storage, XML parsing and patch callbacks. The C++ engine in `app/src/main/cpp/` handles archive I/O, RPF7 metadata, NG processing, OIV mapping, compatibility rules and patch sequencing through JNI.
