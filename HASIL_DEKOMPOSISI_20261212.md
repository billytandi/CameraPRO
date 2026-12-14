# Hasil Dekomposisi Vendor SuperSteady — 12 Desember 2026 (sesi Windows)

**Perangkat:** Samsung Galaxy S21+ / SM-G996B (RRCR100XDJF), Android 15 / API 35
**Workspace PC:** `C:\Users\billy\Documents\CameraPro` (source dari `/sdcard/Documents/CameraPRO-source.zip`)
**Versi terpasang:** CameraPRO **0.7.0-supersteady-session** (priv-app via modul Magisk `camerapro_privapp`, `SYSTEM_CAMERA granted=true`)

> Lanjutan dari `UPDATE_TERBARU.md` + `PROMPT_LANJUT.md`. Semua angka di dokumen ini
> adalah hasil tes langsung malam ini (46 kasus direct-probe, logcat `CameraPRO` + ffprobe),
> bukan rencana.

---

## Ringkasan jawaban

**Vendor SuperSteady di jalur Camera2 direct ternyata BISA jalan** — dengan syarat tertentu:

1. Vendor key (`swVideoStabilization` / `swSuperVideoStabilization`) **wajib di session parameter**, bukan di repeating request.
2. Session parameter **wajib disertai set lengkap ala Samsung Camera VIDEO** (lihat tabel di bawah).
3. Resolusi record **maksimum 1920×1080** untuk mode stabilisasi. Di 3840×2160 HAL menolak configure session.
4. Terbukti mengalir di **ID 52 (tele), ID 56 (main), ID 2 (ultrawide)** @1080p30: ~165–169 captureCompleted / 6 detik.
5. Bukti HAL menerima: log `ExynosCameraMetadataConverterVendor: SWVDIS_MODE(1)`, `SUPER_VDIS_MODE(Enabled)`, `SHOT_MODE(3)`.
6. **Belum terbukti:** efek stabilisasi visualnya (perlu tes gerakan/pan dengan HP dipegang — lihat "Langkah berikutnya").

---

## Dua jebakan operasional yang ditemukan (penting untuk sesi berikutnya)

### 1. HP harus unlocked & visible, atau cameraserver memblokir sesi di tengah jalan

- Gejala: open ID52 ditolak `CAMERA_DISABLED ... disabled by policy`, atau sesi mati ~0,7 detik setelah frame pertama (`captureCompleted=7`).
- Log cameraserver: `Camera 52: Access for "com.camerapro.app" has been restricted, isUidTrusted false, isUidVisible false, procState 12` → `block for PID ...` → `notifyError errorCode=6`.
- Sebab: **keyguard tampil** (window app `mViewVisibility=INVISIBLE`, `isSleeping=true`, state `top-sleeping`) walaupun display ON dan `stay_on_while_plugged_in=15`.
- Fix sebelum tes otomatis: `input keyevent 224` + `wm dismiss-keyguard` + swipe unlock. Sudah dimasukkan ke `investigation/run_matrix.ps1`.
- Ini juga menjelaskan hasil lama yang tidak konsisten (mis. logical ID20 "0 frame" di probe awal).

### 2. Urutan open vs MediaRecorder

- `recorder.prepare()` **sebelum** `openCamera()` → open ditolak restricted.
- Open kamera dulu, baru prepare recorder → open berhasil di attempt pertama.
- Kode direct-probe sudah diurutkan ulang seperti itu.

---

## Nilai session parameter asli Samsung Camera (dari logcat runtime)

Sumber: logcat `com.sec.android.app.camera` mode VIDEO + SuperSteady ON (12 Des 2026, 23:51), tag `BeautyVideoMaker.setSessionKeys` & `SessionConfig.dumpSessionConfig`. Tipe diverifikasi dari `dumpsys media.camera` (tag dictionary) — semua cocok dengan yang sekarang dipakai kode.

| Key | Tipe Java | Nilai VIDEO (Super OFF) | Nilai VIDEO (Super ON) |
|---|---|---|---|
| `samsung.android.control.shootingMode` | Int | 3 (`UNI_SHOOTING_MODE_VIDEO`) | 3 |
| `samsung.android.control.cameraClient` | Int | 0 | 0 |
| `samsung.android.control.recordingMaxFps` | Int | 60 | 60 |
| `samsung.android.control.recordingMinFps` | Int | 30 | 30 |
| `samsung.android.control.swVideoStabilization` | Byte | 1 | 1 |
| `samsung.android.control.swSuperVideoStabilization` | Boolean (byte) | false | **true** |
| `samsung.android.control.recordingDrMode` | Int | 0 | 0 |
| `samsung.android.control.ssmShotMode` | Int | 0 | 0 |
| `samsung.android.control.recordingExtraMode` | Int | 0 | 0 |
| `samsung.android.control.fastCaptureOption` | Int | 0 | 0 |
| `samsung.android.control.specialImageQualityPolicy` | **Long** | 0 | 0 |
| `samsung.android.control.videoBeautyFace` | Boolean | true (tidak kita set) | true |
| `samsung.android.lens.opticalStabilizationOperationMode` | Int (**lens.**, bukan control.) | 1 (repeating) | 1 |

- `cameraClientHint` (Int) dan `operationVerification` (Int, `samsung.android.unihal`) ada di `availableSessionKeys`
  semua kamera, tapi nilainya belum diketahui dari runtime log — sengaja **belum** dipakai.
- SuperSteady versi Samsung **hanya** mengubah `swSuperVideoStabilization=false→true` dari mode video biasa
  (`swVideoStabilization` tetap 1). Jadi mode UI `SUPER` kita sebenarnya = `BOTH`.
- ID 52/56/58/2/20/21/23/50 semuanya punya 15 session keys inti yang sama; logical (0/2/20/3) menambah
  `videoMode`/`videoVdisMode` (unihal).
- Standard `CONTROL_VIDEO_STABILIZATION_MODE` di Samsung Camera video = **0 (OFF)** — stabilisasi murni vendor.

`availableSessionKeys` lengkap (15): recordingMaxFps, recordingMinFps, recordingDrMode, videoBeautyFace,
swVideoStabilization, ssmShotMode, swSuperVideoStabilization, cameraClient, shootingMode,
recordingExtraMode, `android.control.mode (0x00010011)`, cameraClientHint, specialImageQualityPolicy,
fastCaptureOption, operationVerification.

---

## Hasil matriks dekomposisi (ID52 kecuali disebut lain, 6 detik per kasus)

Placement = posisi vendor key stab. "FULL" = set session Samsung lengkap di atas.

| # | Konfigurasi | Hasil |
|---|---|---|
| 01 | OFF, tanpa vendor key, 4K | ✅ 165 frame, 5,64 dtk, 33,8 MB (baseline) |
| 02 | SUPER hanya repeating | ⚠️ session OK, **0 frame** (stall total) |
| 03 | SUPER hanya session (tanpa FULL) | ❌ configure ditolak |
| 04 | SUPER both (tanpa FULL) | ❌ configure ditolak |
| 05 | SUPER session + FULL, 4K | ❌ configure ditolak |
| 06 | SUPER both + FULL, 4K | ❌ configure ditolak |
| 07 | SUPER repeating + FULL | ⚠️ 0 frame |
| 08 | SW_VIDEO repeating | ⚠️ 0 frame |
| 09 | SW_VIDEO session (tanpa FULL) | ❌ configure ditolak |
| 10/11 | BOTH session/both + FULL, 4K | ❌ configure ditolak |
| 12 | OFF + FULL session (kontrol), 4K | ✅ 165 frame — set FULL sendiri aman |
| 13 | REC_FPS60_ONLY both+FULL, fps60 | ✅ merekam tapi tetap ~30 fps (169 frame/5,61 dtk) |
| 14–16 | SUPER session+FULL di ID56/58/2, 4K | ❌ configure ditolak (semua) |
| 17–21 | BOTH/SUPER/SW repeating di ID52/56/2 | ⚠️ 0 frame (semua) |
| 22 | FPS60 paksa AE [60,60] ID52 | ⚠️ 0 frame (stall) |
| 23 | **FPS60 paksa AE [60,60] ID56** | ✅ **441 frame / 5,73 dtk ≈ 76,8 fps**, 3840×2160, 58 Mbps, 42 captureFailed selipan |
| 24 | BOTH repeating + FULL ID52 | ⚠️ 0 frame |
| 25–29 | BOTH/SUPER repeating + preview stream | ⚠️ 0 frame (preview bukan penyebab) |
| 30 | OFF + preview (kontrol) | ✅ 167 frame |
| 31/32 | BOTH repeating + preview @1080p (52/56) | ⚠️ 0 frame |
| 33 | **BOTH session + FULL + preview @1080p ID52** | ✅ **165 frame**, 1920×1080, 5,58 dtk |
| 34 | OFF logical ID20 @1080p + preview | ✅ 165 frame (logical sehat) |
| 35 | BOTH repeating ID20 @1080p | ⚠️ 0 frame |
| 36 | BOTH repeating ID2 @1080p | ⚠️ 0 frame |
| 37 | **BOTH session + FULL @1080p ID52, tanpa preview** | ✅ 166 frame (preview tidak wajib) |
| 38 | BOTH session + FULL + preview @4K ID52 | ❌ configure ditolak → **4K adalah penggagalnya** |
| 39/40 | BOTH session + FULL @1080p ID56 / ID2 | ✅ 167 / 169 frame |
| 42 | SW_VIDEO session + FULL @1080p ID52 | ✅ 166 frame |
| 43 | BOTH session tanpa FULL @1080p+preview | ❌ configure ditolak → **FULL wajib** |
| 44/46 | BOTH placement (session+repeating) @1080p | ⚠️ 0 frame (repeating tetap meracuni) |
| 45 | BOTH session @1080p + streamUseCase VIDEO_RECORD | ❌ configure ditolak (use-case jangan dipakai) |

File bukti ffprobe (di PC `investigation/`):
- `tele52_baseline.mp4` — baseline Linux lama: 3840×2160, 167 frame, 5,59 dtk.
- `super_ID52_case33_1080.mp4` — SUPER session ID52@1080: 1920×1080, 168 frame, 5,58 dtk.
- `offfull_ID52_case12_4k.mp4` — kontrol OFF+FULL ID52@4K: 3840×2160, 169 frame, 5,62 dtk.
- `fps60_ID56.mp4` — paksa AE60 ID56: 3840×2160, 441 frame, 5,73 dtk (≈76,8 fps timestamp).

---

## Kesimpulan teknis

1. **Vendor stab key di repeating request selalu membuat HAL diam total (0 frame, tanpa error).**
   Cara lama (kedua placement) juga gagal karena komponen session-nya.
2. **Di session parameter, key stab ditolak kecuali** didampingi set Samsung lengkap
   **dan** resolusi ≤1080p. Kasus 43 vs 37/33 membuktikan keduanya wajib.
3. Konfigurasi terbukti (direct, 1080p30): `SESSION_ONLY + FULL + optical=1` dengan
   `swVideoStabilization=1` dan/atau `swSuperVideoStabilization=true` di session,
   `shootingMode=3`, `cameraClient=0`, `recordingMaxFps=60`, `recordingMinFps=30`, sisanya 0.
   Default kode sekarang sudah begitu (0.7.0), termasuk cap lebar 1920 untuk mode stab.
4. **4K60 tele (ID52) tidak tersedia**: characteristics maksimal `[30,30]`, paksa AE60 = stall 0 frame.
   **Main camera (ID56) 60fps+ tersedia** via paksa AE `[60,60]` + `recordingMax/MinFps=60`:
   441 frame/5,73 dtk, tapi ada 42 captureFailed selipan (drop ~10%) dan timestamp ~76,8 fps
   (kemungkinan mode sensor 80fps di-binning ke 60 target). Layak dieksplorasi lebih lanjut,
   belum layak disebut "4K60 bersih".
5. HAL di sesi sukses mencatat `SWVDIS_MODE(1)` + `SUPER_VDIS_MODE(Enabled)` dari session param kita.
   Catatan: UniHAL melaporkan `3rdParty VDIS supported: FALSE` + `isSamsungVdisEnabled=false`
   (juga terjadi di Samsung Camera sendiri untuk mode VIDEO — VDIS Samsung berjalan di jalur
   ExynosCameraSec, bukan UniHAL). Satu baris `[Preview Mode] SWVDIS(0)` muncul untuk request
   bergaya preview; arti pastinya untuk stream record kita belum terkonfirmasi — lihat tes gerakan.
6. **Belum terbukti:** apakah frame hasil benar-benar distabilkan (kamera diam selama semua tes).
   Frame mengalir + HAL menerima mode bukan bukti visual stabilisasi.

---

## Cara menjalankan ulang tes (dari PC Windows)

```powershell
$adb = "$env:USERPROFILE\platform-tools\adb.exe"
# HP wajib unlocked dulu:
& $adb shell input keyevent 224; & $adb shell wm dismiss-keyguard; & $adb shell input swipe 540 1800 540 800 200
& $adb shell am force-stop com.camerapro.app
& $adb logcat -c
# Contoh: SUPER via session di tele 1080p, 20 detik
& $adb shell am start -n com.camerapro.app/.MainActivity --es direct_id 52 --es direct_vendor BOTH `
  --es direct_placement SESSION_ONLY --ez direct_full true --ei direct_fps 30 --ei direct_optical 1 `
  --ei direct_maxw 1920 --ei direct_duration 20 --ez auto_direct true
& $adb logcat -d -s "CameraPRO:I" "*:S"
```

Script matriks lengkap: `investigation/run_matrix.ps1 -CaseSet batch1|batch2|batch3|batch4|batch5|batch6|batch7`
(log per kasus di `investigation/logs/`).

Build di Windows: JDK 17 (`C:\Program Files\Microsoft\jdk-17.0.21.103-hotspot`) +
Android SDK (`%LOCALAPPDATA%\Android\Sdk`), `.\gradlew.bat assembleDebug`.
Pasang sebagai priv-app: push APK → timpa
`/data/adb/modules/camerapro_privapp/system/priv-app/CameraPRO/CameraPRO.apk` (root) → reboot.
Update biasa (`adb install -r`) juga bisa selama signature debug PC ini sama.

---

## Tes gerakan dengan HP dipegang (12 Des 2026, 00:51–00:53) — hasil: belum terbukti

User memegang HP dan pan/tilt selama dua rekaman 20 dtk di ID52@1080p30:
OFF (`motion_OFF_52_1080.mp4`, 588 frame) vs BOTH-session (`motion_SUPER_52_1080.mp4`, 589 frame).
Analisis: `investigation/analyze_jitter.py` — phase-correlation FFT per frame (skala 480px),
jitter = RMS residu kecepatan frame setelah dihaluskan (moving average 11 frame ≈ 0,37 dtk).

| Metrik (480px) | OFF | SUPER-session |
|---|---|---|
| Shift median per frame | 7,09 px | 9,07 px (pan take 2 lebih cepat) |
| RMS dx / dy | 10,43 / 3,45 | 12,48 / 1,40 |
| Jitter RMS residual (win 11) | **4,26** | **4,27** |
| Jitter RMS motion-only (win 11) | 3,90 | 4,38 |

**Kesimpulan: tidak ada penurunan jitter yang terukur.** Frame mengalir dan HAL menerima
`SUPER_VDIS_MODE(Enabled)` di session param, tetapi tidak terbukti VDIS benar-benar
menstabilkan frame record kita (sejalan dengan baris HAL `[Preview Mode] SWVDIS(0)`).
Kelemahan tes ini: gerakan kedua take tidak sama (take SUPER lebih cepat & minim tilt),
jadi perbandingan tidak apel-ke-apel. File bukti: `investigation/motion_OFF_52_1080.mp4`,
`investigation/motion_SUPER_52_1080.mp4`.

Kalau mau bukti konklusif: ulangi dengan pola **persis sama** dua kali (mis. pan horizontal
pelan saja, kecepatan dijaga, 20 dtk), atau rekam OFF dan SUPER bergantian 3× dan ambil median.

---

## Langkah berikutnya (urut)

1. **Ulangi tes gerakan dengan pola identik** (opsional, 5 menit) — atau terima status
   "session VDIS diterima HAL, efek visual belum terbukti" dan lanjut.
   Hipotesis lanjutan bila tetap nol: VDIS butuh logical ID20 + preview builder Samsung
   (request preview & record terpisah), atau key `cameraClientHint`/`videoMode` (unihal)
   yang belum terisi, atau stream record harus lewat jalur Samsung CameraSDK.
2. Minimalkan set session: uji FULL subsets (mis. hanya shootingMode+cameraClient+rec*Fps+stab)
   untuk tahu key mana yang benar-benar wajib.
3. Gali nilai `cameraClientHint` dari dex Samsung Camera (xref string) — saat ini tidak dipakai.
4. Mode 60fps ID56: cari kenapa 42 frame gagal & timestamp 76,8 fps; coba AE [60,60] + record 1080p60
   dan durasi lebih panjang; cek apakah Samsung Camera UHD60 juga memakai timestamp sejenis.
5. Logical ID20: sekarang terbukti merekam OFF@1080p. Uji BOTH-session di ID20@1080p
   (zoom mulus 1x↔3x ala Samsung?) — belum dites.
6. Setelah stabilisasi visual terbukti: integrasikan direct recorder jadi mode utama
   (output `Movies/CameraPRO`, audio, preview, perpindahan lensa), baru UI overhaul.
