# Windows program runner (Wine + box64) — plan and honest limits

## What actually has to exist
Wine runs Windows programs on Linux; box64 lets an ARM64 phone run Wine's x86-64 code. Both need a normal Linux
system (glibc), which Android does not have. So the runner is a small **Debian arm64 root filesystem** that the app
starts inside **proot**, with **Xtigervnc** as a virtual screen. The app already contains a VNC viewer, so the
Windows program's window is shown through the same viewer used for the virtual machine.

## Stages
1. **Runtime pack (CI)** – `build-windows-runtime.yml` builds rootfs + box64 + Wine + Xtigervnc and publishes it as a GitHub Release asset. *(written, untested)*
2. **proot for Android (CI)** – `build-proot.yml` repackages Termux's Android proot as `libproot.so`, `libproot-loader.so`, `libtalloc.so` (the only form Android lets an app execute) and publishes a Release. *(written, untested)*
3. **App integration** – `RuntimeManager` downloads/verifies/unpacks the pack from your Release, `WinRunner` starts `proot → Xtigervnc + box64 wine64 explorer /desktop=…` and the existing viewer shows the screen. The app targets API 28 so Android lets it run files from its own storage. *(written, untested)*
4. **Compatibility work** – per-program settings, Visual C++ redistributables, DXVK/Vulkan where the phone's driver allows. *(not started)*

## Limits that will not go away
- No GPU acceleration in this design: software rendering only, so games and Chromium/Electron-based tools are likely slow or fail.
- Anti-cheat protected programs (for example Roblox) are not supported and are not worked around.
- Android 12+ may kill background processes ("phantom process killer") and some devices restrict ptrace, which proot needs.
- The pack is several hundred MB.
