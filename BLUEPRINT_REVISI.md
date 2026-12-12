# BLUEPRINT REVISI TOTAL — FastAutoEngine V3.0 (Native Kotlin)

## 1. Identitas Proyek & Baseline Toolchain
- **Nama Proyek**: FastAutoEngine (`com.fastauto.engine`)
- **Target Rilis**: `versionCode 3`, `versionName "3.0"`
- **Toolchain**: AGP `8.2.2`, Kotlin `1.9.22`, Gradle `8.5`, JDK `17`
- **Target Android**: `minSdk 24` (Android 7.0), `compileSdk 34`, `targetSdk 34` (Android 14+)
- **Arsitektur UI & Bobot**: Pure Android Views (`core-ktx:1.12.0`, `appcompat:1.6.1`), tanpa library runtime tambahan, R8 aktif penuh (`minifyEnabled true`, `shrinkResources true`).

---

## 2. Penguncian Fitur Inti (HARD LOCK — Dilarang Diubah atau Dihapus)
Seluruh fitur berikut wajib tetap ada 100% dan kompatibel mundur (backward compatible) dengan flow Automate lama:
1. **100% True-Idle & ON Instan**:
   - `VirtualDisplay` dilepas (`setSurface(null)`) dan `ImageReader` ditutup total saat tidak dipanggil (beban GPU/CPU 0% saat idle).
   - Menyala seketika (ON instan) saat Automate mengirim permintaan `QUERY_CONDITION` atau saat alat bidik aktif.
2. **Cek Warna Area Sekitar (ROI)**:
   - Mendukung penuh parameter `radius` (1–600), `step` (1–24), `tolerance` (0–255), dan `minMatches` (1–500).
3. **3 Mode Pemilihan Warna Lengkap**:
   - **Mode 1 (`COLOR_MODE_DUAL_SIMULTANEOUS`)**: Dua warna sekaligus dengan logika `AND` / `OR` dan opsi koordinat sama (`sameCoord2`).
   - **Mode 2 (`COLOR_MODE_SINGLE`)**: Satu warna (Warna 1 saja).
   - **Mode 3 (`COLOR_MODE_PICK_ONE`)**: Pilih salah satu (Warna 1 saja atau Warna 2 saja).
4. **Alat Bidik Melayang (Floating Picker) Lengkap**:
   - Panel warna mengambang: pratinjau warna (swatch), koordinat `X`/`Y`, kode `#RRGGBB` real-time, tombol tutup (`✕`), tombol simpan cepat `🎯 Area 1` & `🎯 Area 2` + salin otomatis ke clipboard.
   - Crosshair berlubang (*hollow crosshair*) dapat diseret bebas dengan dukungan area poni (*display cutout*).
   - D-Pad / Joystick melayang (`▲ ◀ ▶ ▼`) geser presisi 1 piksel (ketuk & tahan *auto-repeat*) dengan tombol tengah `✥` untuk memindahkan posisi D-Pad.
5. **Integrasi Protokol Automate / Tasker (Locale Plugin)**:
   - Aksi `EDIT_CONDITION` dan `QUERY_CONDITION`.
   - Kode hasil standar: `SATISFIED (16)`, `UNSATISFIED (17)`, `UNKNOWN (18)`.
   - Variabel wajib tetap dipertahankan: `%fastauto_status`, `%fastauto_detail`, `%fastauto_match_count`.

---

## 3. Target Upgrade (6 Syarat Mutlak)

### A. Paling Cepat (Kecepatan Respons & Pemindaian)
- Ganti pemindaian *row-major* pojok-ke-pojok menjadi algoritma **Center-Out (pusat menyebar per cincin keluar)** agar *early-exit* berhenti dalam mikrodetik begitu warna ditemukan di dekat pusat bidikan.
- Terapkan **Zero-Allocation Hot Path**: fungsi pencocokan warna `inline`, pengembalian hasil dual-match berbasis *bit-packing* `Long` (tanpa alokasi objek `Pair`), dan jalur cepat `pixelStride == 4` untuk pembacaan `ByteBuffer` `RGBA_8888`.
- Tambahkan pengaman antrean pada `PluginFireReceiver` agar polling super-rapat dari Automate tidak menumpuk antrean usang atau memicu ANR.

### B. Paling Akurat (Presisi Piksel, Koordinat & Diagnosa)
- Algoritma **Center-Out** menjamin titik pusat `(cx, cy)` **selalu diperiksa pertama kali** (menutup bug titik pusat terlewati saat `radius` tidak habis dibagi `step`).
- Perbaiki bug **Hex basi** saat membidik: tolak penyimpanan slot jika pembacaan piksel gagal/`N/A` dan kunci konsistensi pasangan `(x, y, hex)`.
- Perbaiki bug **referensi lintas orientasi (Portrait ↔ Landscape)**: simpan snapshot resolusi dan rotasi (`picked_w`, `picked_h`, `picked_rot`) secara terpisah untuk Area 1 dan Area 2 tepat saat tombol bidik ditekan, lalu baca nilai tersebut di `PluginConfigActivity`.
- Tambahkan variabel diagnostik opsional (tanpa merusak variabel lama): `%fastauto_actual_hex1`, `%fastauto_actual_hex2`, dan `%fastauto_latency_ms`.

### C. Paling Canggih (Tahan Layar Statis & Anti-Crash)
- **Adaptive Capture + Static-Screen Compositor Nudge (Tetap 100% True-Idle)**: ganti batas tunggu kaku 120 ms menjadi tunggu adaptif hingga 280 ms (bangun instan dalam belasan ms saat frame masuk). Jika layar 100% statis dan belum ada frame masuk setelah ~80 ms (serta izin overlay aktif), picu penyegaran *compositor* 1×1 piksel transparan sesaat lalu langsung dihapus untuk memaksa *SurfaceFlinger* mengirim 1 frame segar tanpa *background polling*.
- **Generation-Safe ImageReader Reference Counting**: kunci seluruh siklus baca `Image`/`ByteBuffer` dengan penghitung referensi berbasis generasi sehingga `detachAndCloseReaderLocked()` tidak pernah menutup `ImageReader` saat thread lain masih membaca memori (nol risiko *native crash* saat rotasi, stop, atau tutup picker).

### D. Paling Ringan & Tidak Ngelag di HP
- **Zero-Lag Picker Frame Cache (Khusus Saat Alat Bidik Aktif)**: selama alat bidik terbuka, simpan 1 snapshot frame terbaru di memori agar geser crosshair dan D-pad 1 piksel membaca warna dalam < 0,1 ms tanpa macet 120 ms dan tanpa `N/A` di layar diam. Begitu tombol `✕` ditekan, seluruh cache langsung dibebaskan 100% kembali ke *True-Idle*.
- Pindahkan siklus hidup overlay alat bidik ke `ScreenCaptureService` agar `MainActivity` bebas ditutup demi menghemat RAM dan alat bidik tidak lenyap saat membuka aplikasi/game berat.

### E. Bisa Digunakan di Semua HP (Lintas Merk & Versi OS)
- Sinkronisasi status mesin secara *real-time* lewat *state listener* (hapus jeda tebak-tebakan `postDelayed(250)` yang sering meleset di HP berspesifikasi rendah).
- Perbaiki alur tombol matikan mesin agar jalur `ACTION_STOP_SERVICE` berjalan bersih sesuai siklus hidup Android.
- Tampilkan notifikasi singkat apabila sistem mencabut izin `MediaProjection` secara sepihak (`MediaProjection.Callback.onStop()`).
- Tambahkan indikator dan tombol pintas cek **Ignore Battery Optimizations** di `MainActivity` untuk mencegah pembunuhan layanan pada ROM pabrikan agresif (Xiaomi/HyperOS, Oppo/ColorOS, Vivo/Funtouch, Samsung).
- Rapikan percabangan API usang di bawah `minSdk 24` dan perkuat kompatibilitas `MediaProjection` + *display cutout* + *foldable*/resize dinamis di Android 7 hingga Android 15+.

### F. Terbaik (Standar Produksi & Verifikasi Otomatis)
- Pisahkan logika matematika warna, pemetaan rotasi, dan pemindai *Center-Out* ke modul Kotlin murni (`ColorEngineMath.kt`) yang 100% dapat diuji otomatis via JUnit.
- Hapus kode mati (`appContextRef`) dan aturan ProGuard tak terpakai (`EvalOutcome`).
- Dukung *release signing* hibrida di `app/build.gradle` (memakai GitHub Secrets jika tersedia agar bisa update APK tanpa uninstall/kehilangan data bidikan, dengan *fallback* otomatis ke `debug` agar build tidak pernah gagal).
- Pasang gerbang `gradle test` otomatis di GitHub Actions sebelum `assembleRelease`.

---

## 4. Peta Paket Revisi Modular (Split Ringan, Aman & Selalu Hijau)

| Paket | Cara Kirim | Berkas Target | Ruang Lingkup & Jaminan Build |
| :--- | :--- | :--- | :--- |
| **Paket 0** | Manual 1x (GitHub Web) | `.github/workflows/process-revisi.yml`, `.github/workflows/build.yml` | Aktifkan mesin auto-unpack ZIP (folder `revisi_masuk/`, anti-Zip-Slip, antrean `concurrency`, hapus ZIP otomatis) & perbarui `build.yml` (`paths-ignore` + `gradle test` + trigger pasca-unpack). |
| **Paket 1A** | ZIP (`revisi_1A_color_math.zip`) | `app/src/main/java/com/fastauto/engine/ColorEngineMath.kt` *(Baru)* | Modul murni Kotlin: pemindai *Center-Out* zero-allocation, `inline` color match, bit-packed dual count, pemetaan rotasi 0°/90°/180°/270° & radius, parser Hex. *(Kompilasi 100% hijau)*. |
| **Paket 1B** | ZIP (`revisi_1B_capture_service.zip`) | `app/src/main/java/com/fastauto/engine/ScreenCaptureService.kt` | Upgrade inti: hubungkan ke `ColorEngineMath`, *Generation-Safe ImageReader*, *Adaptive Capture + Static-Screen Nudge 1×1* (tetap 100% *True-Idle*), *Picker Frame Cache* nol-lag, *state listener* real-time, notifikasi `onStop()`, hook overlay Service, hapus kode mati & cabang `< API 24`. |
| **Paket 2A** | ZIP (`revisi_2A_picker_controller.zip`) | `app/src/main/java/com/fastauto/engine/FloatingPickerController.kt` *(Baru)* | Controller overlay alat bidik (Panel, Hollow Crosshair, D-Pad 1px) yang berjalan di bawah `ScreenCaptureService`, membaca cache nol-lag, anti-Hex basi, simpan snapshot `(x, y, hex, refW, refH, refRot)` per slot Area 1 & 2. *(Kompilasi 100% hijau)*. |
| **Paket 2B** | ZIP (`revisi_2B_main_activity.zip`) | `app/src/main/java/com/fastauto/engine/MainActivity.kt` | Integrasi ke `FloatingPickerController` di Service, status real-time tanpa `postDelayed`, perbaikan tombol stop mesin, tombol cek *Ignore Battery Optimizations*, bersih dari kode `< API 24`. |
| **Paket 3A** | ZIP (`revisi_3A_plugin_config.zip`) | `app/src/main/java/com/fastauto/engine/PluginConfigActivity.kt` | Pembacaan snapshot orientasi per slot Area 1 & 2, pertahankan 100% 3 mode warna + kompatibilitas bundle lama, pendaftaran variabel opsional `%fastauto_actual_hex1`, `%fastauto_actual_hex2`, `%fastauto_latency_ms`. |
| **Paket 3B** | ZIP (`revisi_3B_plugin_receiver.zip`) | `app/src/main/java/com/fastauto/engine/PluginFireReceiver.kt` | Pengaman antrean eksekutor anti-ANR/anti-tumpuk, teruskan variabel wajib lama + variabel diagnostik baru tanpa memutus flow Automate lama. |
| **Paket 4A** | ZIP (`revisi_4A_build_manifest.zip`) | `app/build.gradle`, `app/src/main/AndroidManifest.xml`, `app/proguard-rules.pro` | Naikkan `versionCode 3` / `versionName "3.0"`, tambah `testImplementation junit`, signing hibrida (Secrets + fallback debug), rapikan ProGuard, validasi manifest. |
| **Paket 4B** | ZIP (`revisi_4B_unit_tests.zip`) | `app/src/test/java/com/fastauto/engine/ColorEngineMathTest.kt` *(Baru)* | Rangkaian Unit Test JUnit menyeluruh: parser Hex, rotasi 0°/90°/180°/270°, jaminan cek titik pusat, Center-Out single & dual AND/OR, Mode 1/2/3, dan uji batas tepi layar. |

---

## 5. SOP Pengiriman & Eksekusi Revisi (Wajib Dipatuhi)
1. **Struktur ZIP**: Semua berkas di dalam ZIP wajib menggunakan jalur persis dari root repositori (contoh: `app/src/main/java/com/fastauto/engine/ColorEngineMath.kt`), tanpa folder pembungkus ekstra.
2. **Lokasi Unggah**: Unggah file ZIP ke folder `revisi_masuk/` di GitHub lalu klik **Commit**.
3. **Urutan Eksekusi**: Unggah **satu file ZIP per commit** secara berurutan (1A → tunggu centang hijau `process-revisi.yml` ±15–20 detik → baru unggah 1B, dst.).
4. **Verifikasi Otomatis**:
   - `process-revisi.yml` otomatis mengekstrak ZIP, menimpa berkas target, menghapus ZIP dari `revisi_masuk/`, dan melakukan commit bersih.
   - `build.yml` otomatis menjalankan `gradle test` lalu `gradle assembleRelease` untuk memastikan 0 error kompilasi, 100% tes lulus, dan APK siap unduh.
5. **Larangan Mutlak**: File di dalam `.github/workflows/` tidak boleh dimasukkan ke dalam ZIP revisi karena diblokir oleh `GITHUB_TOKEN`.
