# IGRUXA_PSP (PlayStation 1 / PSX)

Standalone Android & Android TV PlayStation 1 emulator inspired by **IGRUXA**:
- **Core**: `pcsx_rearmed_libretro_android.so` (`arm64-v8a` + `armeabi-v7a`) — ARM NEON Dynamic Recompiler + native NEON 2x Enhanced Resolution + built-in HLE fallback.
- **Auto BIOS (`BiosManager`)**: works out of the box via built-in HLE BIOS, automatically scans & validates real PS1 BIOS `.bin`/`.zip` (`scph5501.bin`, `scph5500.bin`, `scph5502.bin`, `psxonpsp660.bin`, `scph1001.bin`), auto-links region aliases, and supports 1-tap file/URL/GitHub BIOS setup + automatic TV BIOS sync.
- **Smart PS1 Files (`RomRepository`)**: `.chd`, `.pbp`, `.cue/.bin`, `.iso`, `.img`, `.ccd`, `.m3u`, `.exe`, `.zip` auto-extraction, `.cue` repair/auto-generation, multi-disc `.m3u` generation, and in-game Disc Swap.
- **DualShock + Android TV**: virtual DualShock touch overlay (△ ○ ✕ □, L1/L2/R1/R2, Dual Analog sticks, draggable layout editor), physical DualSense/Xbox/BT controller + rumble + Port 0 TV-remote lock, HDMI Presentation mode, and streamed Wi-Fi TV projection (64 KB chunked TCP, zero OOM on large ISOs/CHDs).
- **Signed Release APK CI**: `.github/workflows/build.yml` produces verified signed `IGRUXA_PSP.apk` on every push.
