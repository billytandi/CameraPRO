# CameraPRO

[![Android CI](https://github.com/billytandi/CameraPRO/actions/workflows/android.yml/badge.svg)](https://github.com/billytandi/CameraPRO/actions/workflows/android.yml)

Aplikasi kamera percobaan untuk Samsung Galaxy S21+ (SM-G996B): enumerasi kamera
fisik/logical tersembunyi (patch cameraserver via Magisk), perekaman direct Camera2
ke ID fisik termasuk telephoto ID 52, mode vendor Samsung (SW/SuperSteady) via
session parameter, dan mode FPS tinggi main camera.

**Versi saat ini:** 0.7.4 (`versionCode 19`) · riwayat di [CHANGELOG.md](CHANGELOG.md)

Repo GitHub (public): <https://github.com/billytandi/CameraPRO>

Status & hasil tes terakhir: lihat **[HASIL_DEKOMPOSISI_20261212.md](HASIL_DEKOMPOSISI_20261212.md)**
dan `UPDATE_TERBARU.md` (ringkasan sesi Linux sebelumnya).

## Build (Windows)

Syarat: JDK 17 + Android SDK command-line tools + platform 35, `adb` terpasang.

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.21.103-hotspot"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat assembleDebug
```

`local.properties` berisi `sdk.dir` mesin ini dan tidak pernah di-commit.

## Build (Linux)

```bash
export JAVA_HOME="$HOME/opt/jdk-17"
export ANDROID_HOME="$HOME/Android/Sdk"
./gradlew :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Versioning

Satu sumber kebenaran: [`version.properties`](version.properties). Gradle membaca
`versionCode`/`versionName` dari file itu, jadi jangan edit angka versi langsung
di `app/build.gradle.kts`.

```bash
./scripts/bump_version.sh 0.7.5 20   # ubah versi + versionCode
# tambahkan entri di CHANGELOG.md, build, lalu:
git add -A && git commit -m "release: v0.7.5"
git tag v0.7.5 && git push origin main --tags
```

Tag `vX.Y.Z` memicu GitHub Actions untuk build APK dan membuat release.
Snapshot otomatis harian memakai `scripts/autocommit.sh` (dijadwalkan lewat
automation OpenCode), dan commit manual tetap dilakukan setiap milestone.

## Pasang ke HP (SM-G996B, root Magisk)

Jangan reboot kecuali perlu — tapi ganti signature mengharuskan pasang via modul:

```powershell
$adb = "adb.exe"  # sesuaikan path
& $adb push app\build\outputs\apk\debug\app-debug.apk /sdcard/CameraPRO_new.apk
& $adb shell am force-stop com.camerapro.app
& $adb uninstall com.camerapro.app    # hanya jika base priv-app masih signature lama
& $adb shell "su -c 'cp /sdcard/CameraPRO_new.apk /data/adb/modules/camerapro_privapp/system/priv-app/CameraPRO/CameraPRO.apk'"
& $adb reboot   # tunggu boot_completed=1, lalu grant CAMERA/RECORD_AUDIO
```

Setelah signature base = debug key PC ini, update berikutnya cukup `adb install -r`.

## Tes direct dari PC (tanpa sentuh HP)

HP wajib **unlocked/visible** (keyguard aktif = cameraserver memblokir kamera hidden).
Script batch: `investigation/run_v072.sh` (mode `hs`, `stab`, `hevc`, `gallery`,
`orientation`). Contoh satu kasus manual ada di `HASIL_DEKOMPOSISI_20261212.md`.
