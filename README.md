# Asisten Order ID Pembaca v2.3.5 (revisi v9)

Aplikasi pendamping mandiri untuk **Lalamove Driver Indonesia** (`com.lalamove.global.driver.sea`) dengan dukungan **Shizuku Shell** untuk Android 15, **OCR layar on-device (Google ML Kit)**, **Floating Widget Overlay**, dan filter **Orderan Searah**.

- Package: `com.assistant.lalamoveauto.pembaca`
- minSdk 26 • targetSdk/compileSdk 35 (Android 15) • Kotlin 1.9.24 • AGP 8.7.3 • Gradle 8.9
- versionName `2.3.5` • versionCode `238`
- Dependensi baru: `com.google.mlkit:text-recognition:16.0.1` (model Latin dibundel di APK, offline)

## Yang baru di revisi v9: membaca layar lewat screenshot Shizuku + OCR ML Kit
Di Android 15 (mis. Infinix XOS), `AccessibilityNodeInfo` dan `uiautomator dump` bisa sama-sama kosong untuk Lalamove Driver. Revisi ini menambah jalur baca ketiga yang tidak bergantung pada pohon aksesibilitas:

1. **Aksesibilitas** tetap dicoba lebih dulu, sama seperti v8.
2. **Screenshot Shizuku + OCR ML Kit (jalur utama cadangan).** Bila aksesibilitas tidak menghasilkan order (teks terbaca < 3, atau ada teks tetapi tanpa tarif "Rp"), aplikasi menjalankan `screencap -p` lewat Shizuku Shell (UserService IPC atau Direct Shell). Bitmap-nya dibaca ML Kit Text Recognition. Jeda antar-screenshot 1,5 detik, atau 3,5 detik bila aksesibilitas membaca teks tetapi tanpa tarif. OCR ditunggu maksimal 2,5 detik.
3. **uiautomator dump** hanya dipakai bila screenshot gagal didapat.

Cara kerja OCR:
- Baris teks ML Kit beserta `boundingBox`-nya dikelompokkan menjadi kartu order. Tiap tarif "Rp" menjadi jangkar satu kartu, dan batas antarkartu diletakkan pada celah vertikal terbesar di antara dua tarif. Header layar dan kartu yang terpotong di tepi layar dipisahkan.
- Setiap kartu dicek dengan filter yang sama persis seperti jalur aksesibilitas: tarif minimal, jarak jemput/antar, Tunai/Non-Tunai, Prioritas/Regular/Pooling, armada, dan **Orderan Searah**. Alamat panjang yang terpecah ke beberapa baris digabung lagi, jadi baris kedua alamat jemput tidak dianggap alamat tujuan.
- Bila metode bayar tidak tertulis, warna ikon dinilai `PaymentColorScorer` langsung pada **bitmap yang sama** (tanpa screencap kedua).
- **Area aksi:** tombol `Ambil` / `Terima` / `Geser` / `Accept` paling bawah di kartu. Mode tap menekan tengah teks tombol. Mode swipe dengan slider "Geser…" menggeser selebar layar pada baris slider.
- **Bila teks tombol tidak terbaca**, aplikasi hanya melakukan **tap di tengah kartu** (biasanya membuka detail order), tidak pernah swipe. Tap ini hanya sekali per order dalam 45 detik, dan tidak dilakukan bila ada tombol Tolak/Lewati, kartu terpotong, atau alamat tidak terbaca. Layar non-order seperti halaman pendapatan tidak akan disentuh.
- Teks pill floating widget dan semua Toast aplikasi ini (selalu diawali "Asisten Order") diabaikan OCR agar tidak terbaca sebagai order.
- Bila resolusi screenshot berbeda dari layar, koordinat dipetakan otomatis. Bila orientasinya berbeda, aksi dibatalkan.

Deteksi Lalamove di layar tetap jalan walau `rootInActiveWindow` = null. Urutannya: root aksesibilitas, lalu event Lalamove dalam 8 detik terakhir, lalu fokus jendela dari `dumpsys window` lewat Shizuku (di-cache 3 detik). OCR tidak dijalankan saat aplikasi lain, notification shade, atau keyboard yang sedang fokus.

### Tes Baca Layar & Diagnostik
- **Tombol ikon pindai** (kotak bergaris) di floating widget = **Tes Baca Layar**. Buka Lalamove Driver, lalu ketuk ikon ini. Aplikasi membaca layar saat itu (aksesibilitas + screenshot + OCR) **tanpa tap/swipe apa pun**, lalu menampilkan hasil singkat sebagai Toast.
- Di layar utama aplikasi, kartu otomasi punya bagian **DIAGNOSTIK BACA LAYAR**. Isinya jumlah blok/baris teks OCR, jumlah kartu, durasi, dan alasan order dilewati. Ketuk untuk melihat detail lengkap: jalur screenshot, ukuran PNG, dan **daftar teks OCR per kartu beserta koordinatnya**. Tombol **Salin** menyalin detail itu ke clipboard.

### Penting: FLAG_SECURE
`screencap` lewat shell **tetap menghitamkan jendela yang memakai `FLAG_SECURE`**. Bila Lalamove Driver benar-benar memakai flag itu, screenshot area Lalamove akan hitam dan OCR tidak bisa membacanya. Diagnostik akan menampilkan **"LAYAR HITAM"** / *"kemungkinan Lalamove memakai FLAG_SECURE"*. Jalankan Tes Baca Layar sekali di HP untuk memastikan jalur OCR benar-benar melihat isi Lalamove.

### Perbaikan kecil lain di v9
- Urutan jarak kini mengikuti posisi teks. Di v8, "Jemput 850 m • Antar 12 km" terbaca sebagai jemput 12 km.
- Teks keterangan jarak ("Jarak 14,2 km", "2,4 km dari Anda") tidak lagi dianggap alamat tujuan.
- UserService punya metode AIDL baru `captureScreenPng()` yang mengirim PNG lewat pipa (bukan `byte[]`, agar tidak terkena batas Binder). Bila gagal, otomatis jatuh ke Direct Shell.
- Nama file preferensi tidak diganti, jadi semua pengaturan & filter v8 tetap terbawa.

## Revisi v7: koneksi Shizuku Shell di Android 15
Aplikasi punya dua jalur koneksi yang dicoba otomatis secara berurutan:

1. **UserService IPC.** `bindUserService` ditunggu maksimal **4 detik**, selalu dengan `debuggable(false)`.
2. **Direct Shell.** Bila UserService tidak merespons, aplikasi tidak menampilkan error timeout. Ia langsung menguji `IShizukuService.newProcess("sh -c id")`. Bila hasilnya `uid=2000` (shell) atau `uid=0` (root), status menjadi **TERHUBUNG (Direct Shell Android 15)**. Jalur ini tidak membutuhkan `app_process`, jadi tetap jalan di ROM yang memblokir atau menggantung UserService.

Status yang tampil di layar:

| Status di layar | Arti |
| --- | --- |
| `Shizuku Shell: BELUM BERJALAN` | `Shizuku.pingBinder()` = false. Buka aplikasi Shizuku lalu tekan Start. |
| `Shizuku Shell: PERLU IZIN` | Ketuk tombol **Minta Izin Shizuku**. |
| `Shizuku Shell: TERHUBUNG (UserService IPC)` | Proses UserService hidup dan `ping()` berhasil. |
| `Shizuku Shell: TERHUBUNG (Direct Shell Android 15)` | Perintah dijalankan langsung oleh server Shizuku. |
| `Shizuku Shell: GAGAL TERHUBUNG` | Keduanya gagal. Detail merah menampilkan exception atau exit code `newProcess`. |

Fitur lain memakai jalur mana pun yang sedang aktif: `screencap` (OCR & warna ikon pembayaran), `input tap`/`input swipe`, dan `uiautomator dump`. Bila UserService mati di tengah jalan, aplikasi otomatis pindah ke Direct Shell.

## Revisi v6

1. **Crash floating widget diperbaiki.** Layout overlay di-inflate dengan tema aplikasi. Di v5 atribut `?attr/selectableItemBackgroundBorderless` tidak bisa dibaca dari Service, sehingga aplikasi crash.
   - `startForeground()` selalu dipanggil lebih dulu dengan tipe `specialUse`.
   - Semua langkah dibungkus `try-catch`. Bila gagal, muncul Toast yang menjelaskan sebabnya dan saklar overlay **otomatis dimatikan**, jadi tidak ada lagi crash berulang.
   - Pill punya tombol **Lalamove** dan bisa digeser.
2. **Status Shizuku real-time.** Ada listener koneksi, verifikasi `ping()`, dan pesan error yang spesifik.
3. **Filter Orderan Searah.** Order hanya diambil bila alamat **tujuan** mengandung salah satu kata kunci.
4. **Tombol BUKA LALAMOVE DRIVER** di layar utama.
5. **Dark mode premium** yang dipaksa konsisten, dengan latar aurora + partikel, kilau bingkai kartu, dan glow pada badge serta tombol utama.

## Cara pakai Orderan Searah
1. Aktifkan **"Aktifkan Filter Orderan Searah"**.
2. Isi kata kunci wilayah tujuan, dipisah koma. Contoh: `Bekasi, Pondok Gede, Cikarang, Cawang`.
3. Tekan **SIMPAN SEMUA PENGATURAN**.

Hal yang perlu diketahui:
- Pencocokan tidak membedakan huruf besar/kecil. `Pondok Gede` juga cocok dengan `Pondokgede`.
- Yang dicek hanya alamat **tujuan**, bukan alamat jemput. Ini berlaku untuk jalur aksesibilitas maupun OCR.
- Bila alamat tujuan tidak bisa dibaca dari kartu order, order **tidak diambil** selama filter aktif. Alasannya tampil di bagian **"Terakhir dilewati"**.

## Cara Build APK Otomatis di GitHub
1. Buat repositori baru yang kosong di GitHub, atau hapus dulu seluruh file lama agar tidak tercampur.
2. Ekstrak seluruh isi file ZIP ini.
3. Unggah seluruh isi folder hasil ekstrak ke root repositori. Pastikan `.github`, `app`, `gradle`, `build.gradle.kts`, dan `settings.gradle.kts` berada langsung di halaman utama repositori.
4. Buka tab **Actions** dan pilih workflow **Build Android APK** (Gradle 8.9, JDK 17 Temurin, `gradle assembleDebug --stacktrace`). Tunggu sampai centang hijau, lalu unduh artefak **`Asisten-Order-ID-Pembaca-2.3.5-debug`**.

Ukuran APK debug bertambah sekitar 4 MB per arsitektur CPU karena model OCR ML Kit dibundel di dalam APK.

## Urutan izin di HP (Android 13–15)
1. **Aksesibilitas**: ketuk *Buka Pengaturan Aksesibilitas*. Bila opsinya abu-abu, buka Info Aplikasi → menu ⋮ → *Izinkan setelan terbatas*.
2. **Shizuku**: jalankan aplikasi Shizuku, lalu ketuk tombol Shizuku di layar utama. Status berubah menjadi **TERHUBUNG (UserService IPC)** atau **TERHUBUNG (Direct Shell Android 15)** dalam beberapa detik. Shizuku wajib untuk jalur OCR (screencap).
3. **Floating Widget**: nyalakan saklar. Aplikasi akan meminta izin *Tampilkan di atas aplikasi lain* dan izin notifikasi (Android 13+).
4. **Uji**: buka Lalamove Driver, ketuk ikon pindai di widget (Tes Baca Layar), lalu cek **DIAGNOSTIK BACA LAYAR** di aplikasi.
