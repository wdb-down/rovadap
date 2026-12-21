# RovaDAP (`id.rovadap.player`)

Pemutar musik Android audiophile ringan yang dioptimalkan untuk perangkat dengan RAM 2 GB.

## Fitur Utama

- **Pemutaran Offline**: DAP Mode khusus pemutar musik, penjelajah folder (mendukung pembacaan `.cue` sheet serta format FLAC, WAV, ALAC, OPUS, OGG, M4A, dan MP3), serta fitur Pocket Lock.
- **DSP 32-bit Float & Parametric EQ**: Pipeline pemrosesan audio 32-bit float dengan 10-Band Parametric EQ (TDF-II), Auto-Preamp, Soft Limiter (`-0.5 dBFS`), ReplayGain, Stereo Balance, dan IEM Crossfeed.
- **Dukungan USB DAC**: Output USB DAC terintegrasi di aplikasi beserta skrip utilitas pendamping pada `tools/rovadap_usb_dac.py` (`tools/README_USB_DAC.md`).
- **Streaming YouTube Music**: Integrasi klien InnerTube dengan cover art ringan (`RGB_565` & disk cache thumbnail 16 MB, cache stream audio 128 MB) di tab Online, DAP Mode, maupun daftar antrean DAP Mode & Player; kategori Home / New Releases / Charts, Detail Album & Artis, indikator interaktif `Radio ON/OFF` (Radio Auto-Queue), tab Pustaka akun, serta mekanisme fallback untuk lagu bertanda usia 17+.
- **Antarmuka & Kompatibilitas**: Tombol `Antrean (N)` pada tab Player serta kompatibilitas notifikasi playback untuk Android 13–15 (`POST_NOTIFICATIONS` & `mediaPlayback` foreground service).

## Tampilan Aplikasi

| Tab Online (`Rova Online`) | Player & Antrean | Dedicated DAP Mode |
| :---: | :---: | :---: |
| <img src="docs/screenshots/online.png" alt="Tab Online RovaDAP" width="240" /> | <img src="docs/screenshots/player.png" alt="Tab Player dan Antrean RovaDAP" width="240" /> | <img src="docs/screenshots/dap-mode.png" alt="Dedicated DAP Mode RovaDAP" width="240" /> |

| Tab DSP / Parametric EQ | Dialog Antrean Online |
| :---: | :---: |
| <img src="docs/screenshots/dsp.png" alt="Tab DSP dan Parametric EQ RovaDAP" width="240" /> | <img src="docs/screenshots/queue.png" alt="Dialog Antrean Lagu Online RovaDAP" width="240" /> |

## Catatan Status `v1.0.0`

- Rilis stabil **v1.0.0** mencakup perbaikan stabilisasi `YouTubeLoginActivity`, tampilan cover art lagu online di kedua daftar antrean, serta polesan UI untuk layar 720×1280.
- Untuk login akun YouTube Music, opsi **Tempel Cookie** tetap tersedia di toolbar sebagai jalur cadangan hemat RAM apabila WebView pada perangkat tertentu bermasalah.

## Build dari Source

Pastikan Android SDK sudah terkonfigurasi pada `local.properties` (`sdk.dir=/path/ke/Android/Sdk`), lalu jalankan perintah berikut dari root proyek:

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

Untuk membuat build release yang ditandatangani (`assembleRelease`), siapkan keystore Anda sendiri dan buat file `keystore.properties` di root proyek (jangan di-commit ke Git) dengan format:

```properties
storeFile=keystore/your-release-key.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=your-key-alias
keyPassword=YOUR_KEY_PASSWORD
```

## Disclaimer

Proyek ini bersifat independen dan **tidak berafiliasi dengan Google maupun YouTube**. Repositori ini tidak menyertakan file keystore penandatanganan, `local.properties`, maupun sesi atau cookie akun apa pun.
