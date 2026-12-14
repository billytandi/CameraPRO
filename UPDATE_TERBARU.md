# Update Terbaru CameraPRO

**Tanggal:** 11 Desember 2026  
**Perangkat:** Samsung Galaxy S21+ / SM-G996B  
**Serial:** RRCR100XDJF  
**Firmware:** G996BXXUJHZF2  
**Android:** 15 / API 35

## Ringkasan Singkat

Root dan akses kamera tersembunyi sudah berhasil dibuka. Telephoto fisik ID 52 sekarang bisa dibuka dan direkam langsung lewat Camera2 dengan resolusi 3840×2160 pada 30 fps.

Yang masih belum berhasil adalah vendor SuperSteady dan 4K60. Keduanya masih perlu pengujian dan penyesuaian session parameter yang benar dari Samsung Camera.

UI/UX final CameraPRO masih ditunda karena fokus saat ini adalah membuktikan fitur kamera terlebih dahulu.

---

## Sudah Berhasil

### 1. Root Aktif

- Magisk v31.1 terpasang dan aktif.
- Ramdisk: Yes.
- Perintah `su -c id` berhasil dan mengembalikan:

```text
uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0
```

- Shell sudah diberikan izin Superuser melalui tab Superuser di Magisk.

### 2. Bootloader dan Firmware

- Bootloader sudah terbuka.
- Firmware resmi yang digunakan sesuai dengan perangkat:

```text
G996BXXUJHZF2/G996BOLEJHZC2/G996BXXSJHZA6/G996BXXUJHZF2
```

- File firmware asli sudah didownload dan diverifikasi MD5.
- Backup boot dan vbmeta original sudah disimpan di:

```text
/home/billy/Downloads/G996B-root/backup-originals/
```

### 3. CameraPRO Menjadi Privileged App

- CameraPRO sudah dipasang sebagai priv-app:

```text
/system/priv-app/CameraPRO/CameraPRO.apk
```

- Permission `SYSTEM_CAMERA` sudah diberikan:

```text
SYSTEM_CAMERA: granted=true
```

Namun, SYSTEM_CAMERA saja terbukti belum membuka hidden camera ID. Gerbang utamanya ada di cameraserver.

### 4. Patch Cameraserver Aktif

Fungsi gate:

```text
isHiddenIdPermittedPackage
```

pada `/system/bin/cameraserver` sudah di-patch agar selalu mengembalikan `true`.

Patch dipasang melalui Magisk module:

```text
camerapro_cameraserver_patch
```

Alamat fungsi yang di-patch:

```text
0x2c52a4
```

Patch yang diterapkan adalah:

```text
mov w0, #1
ret
```

### 5. Hidden Camera ID Terbuka

Setelah patch cameraserver, beberapa hidden camera ID bisa dibaca dan dibuka:

| ID | Keterangan | Status |
|---:|---|---|
| 20 | Logical camera [0, 52, 2] | Sempat streaming, tapi belum konsisten |
| 21 | Logical camera [52, 0] | Kadang timeout / disabled, belum konsisten |
| 23 | Logical camera [0, 2] | OK |
| 50 | Telephoto 5.9 mm | OK |
| 52 | Telephoto 5.9 mm | OK, sudah bisa merekam |
| 56 | Main camera 5.4 mm | OK |
| 58 | Ultrawide 2.2 mm | OK |
| 4 | Depth/system-only camera | Masih terblokir |

### 6. Rekam Langsung Telephoto ID 52 Berhasil

Pengujian dilakukan lewat jalur Camera2 langsung, bukan CameraX.

Hasil baseline dengan vendor mode OFF:

- Camera ID: `52`
- Resolusi: `3840×2160`
- FPS: `30.06 fps`
- Bitrate: sekitar `47.7 Mbps`
- Durasi: sekitar `5.59 detik`
- Format: MP4 / H.264
- Ukuran file di HP: `33,327,725 bytes`

File di HP:

```text
/sdcard/Android/data/com.camerapro.app/files/Movies/CameraPRO_C2/C2_52_20261211_223903.mp4
```

File yang sudah ditarik ke laptop:

```text
/tmp/opencode/c2test/tele52_baseline.mp4
```

Frame sampel dari rekaman menunjukkan permukaan meja/dinding karena HP saat pengujian sedang menghadap ke permukaan dekat tersebut. Jadi, bagian yang terbukti adalah sensor telephoto ID 52 memang bisa streaming dan merekam. Uji framing visual jarak jauh masih perlu dilakukan dengan HP diarahkan ke objek yang jauh.

### 7. Layar HP Dibuat Tidak Mudah Mati

Pengaturan berikut sudah diterapkan:

```text
stay_on_while_plugged_in = 15
screen_off_timeout = 2147483647
lockscreen.disabled = 1
```

Stay-awake saat tercolok terbukti efektif. Lockscreen tetap pernah muncul sekali setelah reboot, tetapi selama tercolok layar dibuat tetap menyala.

### 8. Fitur Dasar CameraPRO yang Sudah Ada

CameraPRO saat ini sudah memiliki:

- Enumerasi kamera publik.
- Pemilihan lensa berdasarkan focal length dan physical ID.
- Pilihan kualitas/resolusi.
- Pilihan FPS.
- Pelaporan status stabilisasi.
- Perekaman ke folder Movies.
- Log diagnostik.
- Retry saat bind kamera.
- Logging gyroscope dan accelerometer.
- Kode GPS tracker dan penulisan GPX, tetapi belum diuji lapangan.
- Fitur cross-camera torch Tier 3 untuk ultrawide menggunakan flash ID 0 saat ultrawide ID 2 sedang streaming.

---

## Masih Mentok / Belum Berhasil

### 1. Vendor SuperSteady di Jalur Camera2 Direct

Pengujian dengan mode vendor `SUPER` melalui jalur Camera2 direct menghasilkan:

```text
DIRECT-REC FAIL stage: IllegalStateException: session configure failed=true
```

File hasil rekaman menjadi 0 byte.

Pengujian sebelumnya lewat CameraX juga belum berhasil. Bedanya:

- Jalur CameraX: sesi sempat lolos, tetapi finalisasi rekaman gagal.
- Jalur Camera2 direct: konfigurasi sesi langsung ditolak HAL.

Artinya, kunci vendor `swSuperVideoStabilization` kemungkinan membutuhkan pasangan session parameter yang benar ala Samsung Camera.

### 2. 4K60 Belum Terbukti

Rentang FPS publik untuk ID 52 yang terbaca sampai sekarang maksimal:

```text
[30,30]
```

Belum ada range publik `[60,60]` untuk ID 52.

Karena itu, 4K60 kemungkinan harus dicoba melalui vendor key:

```text
samsung.android.control.recordingMaxFps
samsung.android.control.recordingMinFps
```

Pengujian ini belum selesai dilakukan pada jalur Camera2 direct.

### 3. Logical ID 20 Belum Konsisten

Logical ID 20 berisi physical camera:

```text
[0, 52, 2]
```

Pada satu pengujian, ID 20 berhasil streaming 5 frame. Pada pengujian lain, hasilnya timeout dengan 0 frame.

Artinya, masih perlu investigasi syarat sesi atau cara Samsung Camera membuka logical camera tersebut.

### 4. ID 4 Masih Terblokir

ID 4 masih gagal dibaca:

```text
Unable to retrieve cameracharacteristics for system only device 4
```

ID ini kemungkinan adalah depth/system-only camera dan tidak menjadi prioritas utama untuk target telephoto.

### 5. Stabilisasi Offline Belum Berhasil

Stabilisasi video offline berbasis gyro/optical flow sudah pernah dicoba, tetapi belum berhasil mengalahkan video asli berdasarkan metrik jitter.

Pengujian visual juga menunjukkan hasil yang terutama terasa seperti crop, bukan peningkatan stabilitas yang jelas.

Jadi, stabilisasi offline **belum dinyatakan berhasil**.

### 6. UI/UX Final Belum Dikerjakan

CameraPRO saat ini masih berupa panel diagnostik/prototype.

Perombakan UI/UX total sengaja ditunda sampai fitur-fitur utama berikut terbukti:

- Telephoto direct recording terintegrasi penuh.
- Vendor SuperSteady atau alternatif stabilisasi yang terbukti.
- 4K60 atau mode FPS tinggi yang terbukti.
- Perpindahan lensa yang mulus.
- Torch lintas kamera.
- GPS telemetry jika nanti diprioritaskan lagi.

---

## Kondisi HP Saat Ini

- ADB terhubung dan authorized.
- Magisk v31.1 aktif.
- Modul priv-app CameraPRO aktif.
- Modul patch cameraserver aktif.
- CameraPRO versi user update yang sedang terpasang: `0.5-directrec2`.
- Catatan: versi tersebut saat ini masih berupa user update di atas priv-app base versi lama. Jika user update diuninstall, tombol Direct REC dapat hilang sampai priv-app module dibangun ulang dengan APK terbaru.
- Mode vendor terakhir yang dipilih di UI adalah `SUPER` dari pengujian terakhir.
- File rekaman telephoto baseline tersimpan di:

```text
/sdcard/Android/data/com.camerapro.app/files/Movies/CameraPRO_C2/
```

---

## Langkah Berikutnya

1. Pisahkan pengujian vendor SuperSteady:
   - Vendor key hanya pada repeating request.
   - Vendor key hanya sebagai session parameter.
   - Vendor key pada keduanya.

2. Ekstrak nilai session parameter persis dari Samsung Camera, terutama:
   - `shootingMode`
   - `cameraClientHint`
   - `cameraClient`
   - `opticalStabilizationOperationMode`
   - `recordingMaxFps`
   - `recordingMinFps`

3. Tes ulang mode berikut pada jalur Camera2 direct:
   - `SW_VIDEO`
   - `SUPER`
   - `BOTH`
   - Mode 60 fps

4. Jika ID 52 tidak mendukung SuperSteady atau 60 fps, ulangi pengujian pada:
   - ID 56 sebagai kamera utama 5.4 mm.
   - ID 2 atau ID 58 sebagai ultrawide.

5. Uji framing telephoto jarak jauh:
   - Arahkan HP ke objek yang jauh.
   - Rekam dengan ID 52.
   - Bandingkan framing dan kualitasnya dengan mode 3x bawaan Samsung Camera.

6. Selidiki logical ID 20:
   - Apakah membutuhkan session parameter khusus?
   - Apakah membutuhkan pemilihan physical stream tertentu?
   - Apakah bisa dipakai untuk perpindahan zoom optik yang mulus?

7. Setelah fitur terbukti, barulah direct recorder diintegrasikan menjadi mode utama CameraPRO:
   - Output ke `Movies/CameraPRO`
   - Audio track
   - Preview surface
   - Perpindahan lensa publik dan hidden ID
   - Cross-camera torch
   - Sidecar gyro/GPS bila diperlukan

---

## Kesimpulan

Sampai tahap ini, pencapaian terbesar adalah:

> **Telephoto fisik tersembunyi ID 52 berhasil dibuka dan direkam langsung pada 3840×2160@30 lewat Camera2.**

Pekerjaan utama berikutnya adalah membuktikan vendor SuperSteady dan 4K60 melalui konfigurasi sesi yang benar, lalu mengintegrasikan direct recording tersebut menjadi mode perekaman utama CameraPRO.
