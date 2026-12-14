# Update Otomatis Sesi Linux — 14 Desember 2026

**Perangkat:** Samsung Galaxy S21+ / SM-G996B (RRCR100XDJF), Android 15 / API 35
**Versi terpasang:** CameraPRO **0.7.1-subsetprobe** (versionCode 16, priv-app via modul Magisk `camerapro_privapp`)
**Source dikerjakan:** `~/Documents/CameraPro-Windows` (copy Linux dari workspace Windows `C:\Users\billy\Documents\CameraPro`)

> Lanjutan dari `UPDATE_20261212_HASIL.md` + `UPDATE_20261213_HASIL.md`.
> Semua tes di bawah otomatis via adb intent `direct_*`, logcat tag `CameraPRO`, 6 detik per kasus kecuali disebut lain.

---

## Perubahan source (v0.7.1-subsetprobe)

Extra intent baru di `DirectProbeConfig` (backward compatible, default = perilaku v0.7.0):

| Extra | Fungsi |
|---|---|
| `direct_full_mask` (int) | Bitmask subset companion keys FULL: bit0 shootingMode, bit1 cameraClient, bit2 recordingDrMode, bit3 ssmShotMode, bit4 recordingExtraMode, bit5 fastCaptureOption, bit6 specialImageQualityPolicy, bit7 pasangan recordingMax/MinFps. Key vendor stab diatur oleh placement, bukan mask ini. |
| `direct_session_type` (int) | `SessionConfiguration` type: 0=REGULAR, 1=HIGH_SPEED. |
| `direct_client_hint`, `direct_opverify`, `direct_videomode`, `direct_videovdis` (int) | Set key session opsional tersebut bila diberikan. |

Nama key terkonfirmasi dari `dumpsys media.camera`: `samsung.android.control.cameraClientHint`,
`samsung.android.unihal.videoMode`, `samsung.android.unihal.videoVdisMode`,
`samsung.android.unihal.operationVerification` (semua int32).

### Cara pasang (penting untuk sesi berikutnya)

- `adb install -r` **gagal** (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`, signature debug Linux ≠ signature debug Windows yang menandatangani v0.7.0).
- Tulis langsung ke `/data/adb/modules/...` dari `adb shell su` juga **Permission denied** (namespace), termasuk `su -mm`.
- **Jalur yang berhasil:** buat zip modul Magisk (id tetap `camerapro_privapp`, isi `system/priv-app/CameraPRO/CameraPRO.apk` + `system/etc/permissions/privapp-permissions-com.camerapro.app.xml`), push ke `/data/local/tmp/`, jalankan `su -c 'magisk --install-module <zip>'`, lalu `adb reboot`.
- Backup APK v0.7.0: `backup-v0.7.0.apk` di folder project ini, dan di HP `/data/local/tmp/CameraPRO-v070-backup.apk`. Rollback = bungkus APK itu jadi modul zip yang sama → `--install-module` → reboot.
- `local.properties` sudah dikembalikan ke path SDK Windows (`C:\Users\billy\AppData\Local\Android\Sdk`). Kalau build di Linux, arahkan dulu ke SDK Linux.

---

## Hasil 1 — Ablation set FULL: hanya pasangan recordingMax/MinFps yang wajib

ID52, `BOTH` + `SESSION_ONLY` + FULL(mask) @1920×1080p30, `optical=1`, vendor stab keys selalu ada via placement:

| Mask | Keterangan | Hasil |
|---:|---|---|
| 255 | Semua key (sanity) | ✅ 161 frame |
| 254 | Tanpa shootingMode | ✅ 166 frame |
| 253 | Tanpa cameraClient | ✅ 166 frame |
| 251 | Tanpa recordingDrMode | ✅ 166 frame |
| 247 | Tanpa ssmShotMode | ✅ 165 frame |
| 239 | Tanpa recordingExtraMode | ✅ 165 frame |
| 223 | Tanpa fastCaptureOption | ✅ 165 frame |
| 191 | Tanpa specialImageQualityPolicy | ✅ 166 frame |
| 127 | Tanpa pasangan recMax/MinFps | ❌ **configure ditolak** |
| 128 | **Hanya** pasangan recMax/MinFps | ✅ 165 frame |
| 0 | Tanpa companion sama sekali | ❌ **configure ditolak** |

**Kesimpulan:** resep minimal vendor stab di session = key stab (dari placement) +
`recordingMaxFps`/`recordingMinFps` + `opticalStabilizationOperationMode=1` di repeating.
7 companion key Samsung lainnya tidak wajib untuk configure/streaming @1080p30 di ID52.

Catatan ukuran file: kasus-kasus pagi ini (07:54–07:58) berukuran ~16 KB karena HP menghadap
permukaan gelap (preview hitam, terkonfirmasi screenshot) — bukan regresi. Kasus setelahnya
berukuran normal ~14 MB.

## Hasil 2 — High-speed session: butuh jalur kode lain

`direct_session_type=1` (SESSION_HIGH_SPEED) di ID56/ID0 @1080p & 720p:
session **configured**, lalu langsung gagal:

```text
UnsupportedOperationException: Constrained high speed session doesn't support this method
```

sebab `setRepeatingRequest` tidak didukung constrained HS — harus lewat
`createHighSpeedRequestList(...)` + `setRepeatingRequest(List, ...)`, dan pemilihan AE range
untuk 120fps harus dari characteristics HS (range publik ID56/ID0 hanya sampai `[8,30]`, probe
memilih `[8,30]` untuk fpsReq=120). Belum diimplementasikan; ini pekerjaan kode lanjutan,
bukan sekadar parameter.

## Hasil 3 — Key opsional (clientHint / unihal): diterima, tapi bukan tuas app

| Kasus | Hasil |
|---|---|
| ID52 BOTH FULL(mask128) + `cameraClientHint=0` | ✅ 165 frame |
| ID52 BOTH FULL(mask128) + `cameraClientHint=1` | ✅ 165 frame |
| ID20 BOTH FULL(mask128) + `videoMode=31` | ✅ 163 frame |
| ID52 BOTH FULL(mask128) + `videoVdisMode=1` | ✅ 165 frame |
| ID52 BOTH FULL(mask128) + `operationVerification=0` | ✅ 165 frame |

Reverse-engineering `SamsungCamera.apk` (jadx `classes3.dex`):

- `cameraClientHint`, `unihal.videoMode`, `unihal.videoVdisMode` hanya muncul sebagai
  `new CaptureRequest.Key(...)` **tanpa disimpan ke field** di `SemCaptureRequest`/`SemCaptureResult`
  — tidak ada satu pun kode app Samsung yang meng-set nilainya.
- `operationVerification` bahkan tidak ada string-nya di dex Samsung Camera.
- `dumpsys media.camera` menunjukkan HAL sendiri yang mengisi `videoMode=[31]` pada sesi record kita.

**Kesimpulan:** key-key ini dikelola framework/HAL (berdasarkan identitas client/sesi), bukan
nilai yang di-set app. Tidak ada "nilai Samsung" untuk ditiru dari dex; menyetelnya dari app
kita diterima HAL tetapi tidak terbukti mengubah perilaku apa pun.

---

## File bukti

Di HP (`/sdcard/Android/data/com.camerapro.app/files/Movies/CameraPRO_C2/`):
hasil ablation bernama `C2_52_BOTH_SESSION_ONLY_FULL_FM<mask>_20261214_*.mp4`
(FM127 & FM0 = 0 byte / configure gagal; sisanya MP4 valid), HS bernama `*_ST1_*` (0 byte),
key opsional bernama `*_CH0/CH1/VM31/VD1/OV0_*`.
Log per kasus di laptop Linux: `/tmp/opencode/check/logs2/`.

## Yang tersisa (bukan otomatis murni)

1. **Tes gerak visual** (perlu HP dipegang): golden reference Samsung Camera stok SuperSteady ON
   vs pan identik OFF/BOTH-session, 3× bergantian, median jitter — satu-satunya bukti efek VDIS.
2. **High-speed 120fps:** implementasikan jalur `createHighSpeedRequestList` di probe.
3. Setelah VDIS visual terbukti: integrasikan direct recorder jadi mode utama
   (resep minimal sekarang: stab keys session-only + recMax/MinFps + optical=1, maks 1080p),
   baru UI overhaul.
