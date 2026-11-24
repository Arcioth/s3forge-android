# s3forge-android

Native Kotlin + WebView Android USB-OTG custom flasher and firmware vault for **ESP32 / ESP32-S3** (built for Android 12 / Huawei HarmonyOS 3 and newer).

## Features
- **Zero-root USB Host OTG drivers:** QinHeng CDC-ACM (`1A86:55D3`), Espressif USB-JTAG/Serial (`303A:1001`), CH340/CH341, CP210x, and FTDI
- **Full Espressif SLIP + Stub flasher:** `FLASH_DEFL_*` zlib-compressed flashing, `FLASH_MD5` verification, `READ_FLASH` (`0x8000` partition table reader), full erase, and hard reset
- **Compatible `.zip` & `.bin` flashing:** Supports `esp32-flash-tool` `.zip` bundles (`partitions.csv`) and multi-offset `.bin` segments via Android document picker + `0x0` `.bin`/`.zip` export
- **Pure-Kotlin ESP-IDF NVS v2 generator:** Generate and flash Wi-Fi/config NVS images (`0x9000`) offline
- **Built-in Offline Vault:** `zombies-s3`, `pubg-s3`, `hyperion-s3`, `okey101-s3`
- **USB Serial Monitor:** Live UART console & TX input over USB-C OTG

## Install
Download `s3forge-android-v1.0.0.apk` from [Releases](https://github.com/Arcioth/s3forge-android/releases) or install over ADB:
```bash
adb install -r app-debug.apk
```
