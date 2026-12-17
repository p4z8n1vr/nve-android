# NVE Patcher

An offline Android tool for applying **NaturalVision Evolved Classic** to the Fuzzy port of GTA V. It reads the OIV installer, patches copies of the required RPF archives, and exports DLC packs for manual installation.

## Requirements

- Android 11 or later on an ARM64 device
- A NaturalVision Evolved Classic `.oiv` installer for GTA V Legacy
- Original RPF archives and a compatible `libgtav.so` from your Fuzzy installation
- Free space for extracted assets, temporary files, and patched archives

Game files and mod assets are not included.

## Patch the archives

1. Open NVE Patcher and grant **All files access**. The app creates its workspace at `/storage/emulated/0/NVE-Android/`.
2. Place exactly one `.oiv` in the workspace root and copy `libgtav.so` to `lib/libgtav.so`.
3. Tap **Refresh files**. Copy the listed archives into `input/`, preserving each relative path. For example, place `update/update.rpf` at `input/update/update.rpf`.
4. Empty `output/` by moving any previous results elsewhere. Tap **Refresh files** again.
5. Enable **Allow raw PC RSC7 import** and leave **Register exported DLCs in dlclist.xml** enabled. Raw import copies PC resources without converting them, so compatibility can vary.
6. Tap **Extract OIV & patch RPFs** and confirm.

**Wait for `output/SUCCESS.txt` before installing anything.** If the patch fails, check `output/patch.log` when available.

## Install or restore

Back up the original game files before replacing them.

| Patch output | Destination in the game directory |
| --- | --- |
| Patched RPF archives under `output/` | Matching relative paths, such as `update/update.rpf` |
| Each folder under `output/dlcpacks/` | `update/android/dlcpacks/<pack-name>/` |

DLC registration updates `dlclist.xml` only. Copy the exported packs manually and keep existing packs in place.

To roll back, restore the original archives from your backup and remove only the DLC packs added during installation.

## Build

Use a full Git clone with JDK 27, Android SDK 37.2, Build Tools 37.0.0, NDK 30.0.16248370, and CMake 4.1.2.

```sh
./gradlew assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/`

## Credits

- **Rockstar Games**: Grand Theft Auto V
- **[Razed Mods](https://razedmods.com/gtavlegacy)**: NaturalVision Evolved for GTA V Legacy
- **[thegwchr](https://t.me/thegooneralwheelchair)**: GTA V native Android port
- **[zlib](https://zlib.net/)**: Decompress archive data

## Technical references

- **[OpenIV-PackageFormat](https://github.com/OpenIV-Team/OpenIV-PackageFormat)**: OIV package structure and `assembly.xml` directives
- **[CodeWalker](https://github.com/dexyfex/CodeWalker/blob/master/CodeWalker.Core/GameFiles/RpfFile.cs)**: Reference implementation for GTA V RPF archives
