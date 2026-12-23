# xdown

Pengunduh media Android ringan dan bebas iklan untuk X, YouTube, TikTok, Instagram, Reddit, serta situs streaming berproteksi jaringan maupun anti-bot. Dibangun dengan antarmuka gelap 2-tab yang bersih, dukungan unduhan latar belakang, dan mesin bypass lokal tanpa VPN eksternal.

![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square)
![Language](https://img.shields.io/badge/Language-Kotlin-7F52FF?style=flat-square)
![Version](https://img.shields.io/badge/Release-v2.0-60A5FA?style=flat-square)

---

## Fitur Utama

* **Antarmuka 2-Tab Bersih:** Fokus pada dua tampilan utama (`Beranda` dan `Unduhan`) tanpa iklan, popup, pelacak, atau tab browser permanen.
* **Pilihan Kualitas & Audio:** Mendukung kualitas `Terbaik`, `720p`, `480p`, serta ekstraksi audio `MP3`.
* **Pratinjau Tautan Otomatis:** Menampilkan thumbnail 16:9, judul, dan informasi durasi/domain setelah tautan ditempel atau dibagikan.
* **Grafik Kecepatan Real-Time:** Sparkline kecepatan unduhan beserta indikator puncak kecepatan, dilengkapi log aktivitas lipat dan kartu progres yang dapat ditutup.
* **Tahan Pindah Aplikasi:** Berjalan di atas `Foreground Service` dengan notifikasi progres, tombol batalkan langsung dari panel notifikasi, dan `WakeLock`.
* **Antrean & Menu Bagikan:** Mendukung antrean banyak tautan (dengan pencegahan duplikat) serta menerima tautan langsung lewat menu **Bagikan** Android.
* **Mode Privat & Galeri Internal:** Menyimpan hasil unduhan ke brankas internal bertanda `.nomedia` agar tersembunyi dari Galeri sistem, lengkap dengan pratinjau frame video asli, pemutar, bagikan, dan hapus permanen.
* **Pembatalan Instan & Bersih Cache:** Membatalkan unduhan langsung memutus koneksi aktif dan membersihkan seluruh berkas segmen sementara secara otomatis.

## Arsitektur Mesin Unduhan (5 Lapis)

| Lapisan | Komponen | Fungsi |
| :--- | :--- | :--- |
| **1. Jalur Cepat** | `yt-dlp` + `FFmpeg` | Menangani tautan publik standar (X, YouTube, TikTok, IG, Reddit, dll.) secara langsung. |
| **2. Anti-Blokir Jaringan** | `LocalBypassProxy` | Proxy lokal dengan DNS-over-HTTPS (`1.1.1.1`, `1.0.0.1`, `8.8.8.8`) dan pemecahan `ClientHello` di level TLS Record tepat pada domain SNI (pola NoDPI) tanpa VPN. |
| **3. Verifikasi On-Demand** | `StreamResolverDialog` | Muncul otomatis hanya saat situs memunculkan proteksi anti-bot/Cloudflare `403`. Memblokir domain iklan/popunder, mendukung redirect mirror, dan menyadap aliran `.m3u8` / `.mpd` / `.mp4`. |
| **4. Mesin HLS Native** | `NativeHlsDownloader` | Mengunduh playlist dan segmen HLS melalui stack BoringSSL bawaan Android lengkap dengan header CORS browser (`Sec-Fetch-*`, `Referer`, `Origin`, `Cookie`), dekripsi `AES-128`, dukungan fMP4 (`#EXT-X-MAP`), dan hingga 8 jalur paralel sebelum di-remux secara lokal. |
| **5. Jalur Cadangan** | `DownloadEngine` | Menerapkan sesi hasil verifikasi dan header browser ke `yt-dlp` bila aliran non-HLS membutuhkan autentikasi tambahan. |

## Privasi & Keamanan Sesi

* **Tidak ada sesi tertanam di APK atau repo:** Berkas `cookies.txt` dikecualikan lewat `.gitignore` dan tidak pernah disertakan dalam rilis publik.
* **Penyimpanan lokal penuh:** Login X maupun impor sesi (`cookies.txt` format Netscape) hanya disimpan di direktori internal perangkat (`filesDir`) dan tidak dikirim ke server pihak ketiga mana pun.
* **Konten publik tidak wajib login:** Sesi X hanya diperlukan untuk konten terbatas usia (*age-restricted*), akun privat yang diikuti, atau saat akses tamu dibatasi.

## Lokasi Penyimpanan

* **Video publik:** `Movies/XDownloader`
* **Audio (MP3) publik:** `Music/XDownloader`
* **Mode Privat:** Penyimpanan internal aplikasi (`filesDir/private_vault/`, tersembunyi dari Galeri)

## Instalasi

1. Unduh berkas `xdown-v2.0.apk` dari halaman [Releases](../../releases).
2. Pasang di perangkat Android (izinkan pemasangan dari sumber tidak dikenal jika diminta).
3. Opsional: buka menu **Pengaturan** di pojok kanan atas untuk mengatur Mode Privat, Unduh Cepat, Auto-Share, atau sesi X.

## Build dari Source

Prasyarat: JDK 17, Android SDK, dan Gradle 8.9+.

```bash
git clone [https://github.com/WahyuPENS/xdown.git](https://github.com/WahyuPENS/xdown.git)
cd xdown
gradle assembleDebug
```

Hasil build akan tersedia di `app/build/outputs/apk/debug/app-debug.apk`.

## Struktur Kode Inti

```text
app/src/main/java/com/xdown/app/
├── MainActivity.kt              # UI 2-tab, pratinjau tautan, pengaturan, & daftar unduhan
├── DownloadEngine.kt            # StateFlow orkestrator unduhan, antrean, & pembersih cache
├── DownloadForegroundService.kt # Foreground service notifikasi progres & WakeLock
├── LocalBypassProxy.kt          # Proxy lokal DoH + TLS Record SNI splitting
├── StreamResolverDialog.kt      # Verifikasi halaman on-demand + penyadap aliran & pemblokir iklan
├── NativeHlsDownloader.kt       # Pengunduh HLS paralel BoringSSL + server remux localhost
├── MediaPreviewFetcher.kt       # Pengambil thumbnail OpenGraph & metadata
├── SpeedGraphView.kt            # Custom View grafik kecepatan real-time
├── VaultManager.kt              # Pengelola riwayat & status privat unduhan
├── VaultThumbnailLoader.kt      # Ekstraktor thumbnail frame video lokal dengan LruCache
└── LoginActivity.kt             # WebView opsional untuk menyimpan sesi X secara lokal
```

## Catatan

Proyek ini dibuat untuk keperluan pribadi dan pembelajaran. Pengguna bertanggung jawab penuh atas kepatuhan terhadap ketentuan layanan dan hak cipta dari masing-masing platform sumber media.

---

**xdown v2.0** · by : Wahyu Wardana
