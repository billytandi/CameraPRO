# Prompt untuk Melanjutkan CameraPRO

Copy-paste teks di bawah ini ke sesi OpenCode berikutnya:

```text
Lanjutin project CameraPRO di Samsung Galaxy S21+ (SM-G996B) ini.

Baca dulu ringkasan terakhirnya dari HP:
- File: /sdcard/Documents/UPDATE_TERBARU.md
- Saya sudah colok HP via USB dan USB debugging aktif. Pakai adb untuk pull/baca file itu kalau tidak ada di workspace.

Konteks singkat supaya tidak mulai dari nol:
- HP sudah di-root pakai Magisk v31.1, `su` sudah jalan, Shell sudah di-grant superuser.
- Bootloader terbuka. Knox trip permanen, sudah diterima.
- CameraPRO sudah jadi priv-app di /system/priv-app/CameraPRO/CameraPRO.apk dengan SYSTEM_CAMERA granted.
- Ada patch cameraserver lewat Magisk module camerapro_cameraserver_patch di fungsi isHiddenIdPermittedPackage (0x2c52a4) supaya hidden camera ID bisa dibuka.
- Telephoto fisik ID 52 sudah terbukti bisa direkam langsung lewat Camera2 direct: 3840x2160@30, file baseline ada di /sdcard/Android/data/com.camerapro.app/files/Movies/CameraPRO_C2/C2_52_20261211_223903.mp4
- Vendor SuperSteady di jalur direct masih gagal di session configure. 4K60 juga belum terbukti.
- Stabilisasi offline TIDAK berhasil, jangan diklaim berhasil. Hasilnya dulu hanya terasa crop.
- UI/UX overhaul total ditunda dulu. Fokus=buktikan fitur kamera dulu.
- Folder project asalnya di laptop Linux: /home/billy/Documents/CameraPRO
- Source project (tanpa folder build) sudah di-zip dan disimpan di HP: /sdcard/Documents/CameraPRO-source.zip
  Kalau sekarang di Windows dan workspace masih kosong: adb pull file zip itu dari HP, extract, lalu buka folder hasil extract sebagai workspace. Project-nya bukan di folder HP, tapi di dalam zip itu.

Yang harus kamu kerjakan berikutnya, urut:
1. Cek adb devices, pastikan HP ke-detect. Jangan reboot HP kecuali perlu.
2. Baca UPDATE_TERBARU.md dari HP, lalu cek kondisi terakhir: modul Magisk aktif, CameraPRO terinstall versi apa.
3. Lanjutkan dekomposisi vendor SuperSteady di jalur Camera2 direct:
   - Tes vendor key hanya di repeating request saja (tanpa session parameter).
   - Tes vendor key hanya di session parameter saja.
   - Catat hasil configure/streaming tiap varian.
4. Gali nilai session parameter persis dari Samsung Camera (shootingMode, cameraClientHint/cameraClient, opticalStabilizationOperationMode, recordingMaxFps/MinFps) sebelum menebak-nebak lagi.
5. Tes ulang mode SW_VIDEO, SUPER, BOTH, lalu mode 60fps di ID 52. Kalau ID 52 mentok, coba ID 56 (main 5.4mm) dan ID 2/58 (ultrawide).
6. Setelah ada yang terbukti jalan, baru integrasikan direct recorder jadi mode utama CameraPRO. UI overhaul paling akhir.

Kerjakan langsung, jangan cuma kasih rencana. Tiap langkah yang berhasil/gagal lapor singkat pakai logcat CameraPRO dan hasil ffprobe file mp4-nya.
```

## Catatan kalau prompt di atas dijalankan di Windows

- Langkah 0 di Windows: colok HP ke Windows, lalu jalankan `adb pull /sdcard/Documents/CameraPRO-source.zip` (sesuaikan path hasil pull), extract zip-nya, dan buka folder hasil extract sebagai workspace OpenCode. Zip ini berisi source project CameraPRO versi Linux, tanpa folder `app/build` dan tanpa `local.properties` (path SDK Linux) supaya bisa dibangun ulang di Windows.
- Pastikan folder project CameraPRO sudah dicopy ke Windows dan dibuka sebagai workspace OpenCode.
- Pastikan `adb` bisa dipanggil. Kalau tidak ada di PATH, cari `platform-tools` Android SDK di instalasi Windows.
- File ringkasan tetap aman di HP: `/sdcard/Documents/UPDATE_TERBARU.md`
- File ini juga disimpan di HP: `/sdcard/Documents/PROMPT_LANJUT.md`
