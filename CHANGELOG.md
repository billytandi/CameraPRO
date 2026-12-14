# Changelog

Semua perubahan penting CameraPRO. Format mengikuti
[Keep a Changelog](https://keepachangelog.com/id/1.1.0/), versi mengikuti
[SemVer](https://semver.org/lang/id/).

Sumber kebenaran versi ada di [`version.properties`](version.properties);
`versionCode`/`versionName` di Gradle dibaca dari file itu.

## [Unreleased]

## [0.7.4] - 2026-12-14

### Added
- Orientasi dinamis: `MainActivity` memakai `screenOrientation="user"` dan
  `configChanges`, sehingga UI serta `orientationHint` mengikuti rotasi layar.
- Batch uji `./run_v072.sh orientation` untuk merekam dalam posisi landscape.

### Verified
- Landscape: `display=90` menghasilkan `orientationHint=0`, file 1920×1080
  tergenerate dan masuk MediaStore.
- HEVC 4K30 ID56: 109 frame selesai, 0 gagal.
- HEVC 4K60 ID56: 437 frame selesai, 42 gagal (±8,8% drop) — masih diketahui
  belum bersih.

## [0.7.3] - 2026-12-14

### Fixed
- High-speed 120 fps tidak lagi memilih rentang AE lebar `[30,120]` yang
  membuat HAL berhenti di 30 fps. Pemilihan sekarang memprioritaskan rentang
  eksak `[120,120]`, lalu rentang tersempit, dengan fallback aman.
- Log per ukuran menampilkan rentang FPS high-speed yang tersedia.

### Verified
- ID56 1920×1080 dan 1280×720, ID0 1080p, ID20 1080p: rata-rata 118 fps
  (681–691 frame per klip ~5,8 detik) berdasarkan `stts` MP4.

## [0.7.2] - 2026-12-14

### Added
- Jalur perekaman high-speed memakai `createHighSpeedRequestList` +
  `setRepeatingBurst`.
- Output MediaStore `Movies/CameraPRO` (opsional via `direct_gallery`).
- Torch lintas kamera saat perekaman direct.
- `direct_hevc` untuk memaksa HEVC pada uji 4K non-high-speed.
- HEVC-first pada high-speed dengan fallback otomatis ke H.264.

### Fixed
- Race stop/close pada recorder dan state rekaman Compose.
- Guard `BOTH` + vendor stabilization dipaksa menjadi `SESSION_ONLY`.
- `pending.start()` yang gagal tidak meninggalkan state gyro/collecting.
- `Recording.close()` memakai objek session yang benar.
- Finalisasi MediaStore hanya setelah stop sukses.
- Abort dini saat HAL stall dan filter teardown.
- FPS recorder vendor-60 tidak lagi turun ke 30.

### Verified
- Stab 1080p30 pada ID52/56/2 dengan resep vendor `BOTH`/`SUPER`,
  `SESSION_ONLY`, FULL, `optical=1`, lebar maksimum 1920.
- 4K30 direct pada ID52/56, 1080p30 pada ID20/52/56/2.
- Torch lintas kamera dan output galeri.

## [0.7.1] - 2026-12-14

### Added
- Probe subset key vendor Samsung untuk menemukan key minimum yang diperlukan.

### Verified
- Di antara companion key, hanya `recordingMaxFps`/`recordingMinFps` yang
  wajib; mask 127/0 gagal configure.
- ID56 4K60 dengan `REC_FPS60_ONLY` + `BOTH` + AE60: 426 selesai / 40 gagal
  (±8,6% drop).
- ID52 60 fps tidak didukung secara meyakinkan.

## [0.7.0] - 2026-12-14

### Added
- Baseline direct Camera2: enumerasi ID tersembunyi, perekaman ke ID fisik
  (termasuk telephoto ID52), mode vendor stabilization via session parameter,
  dan probe FPS tinggi.
- Modul priv-app CameraPRO + izin `SYSTEM_CAMERA`.
