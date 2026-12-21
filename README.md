# RovaDAP (`id.rovadap.player`)

Pemutar musik Android audiophile ringan yang dioptimalkan untuk perangkat dengan RAM 2 GB.

## Fitur Utama

- **Pemutaran Offline**: DAP Mode khusus pemutar musik, penjelajah folder (mendukung pembacaan `.cue` sheet serta format FLAC, WAV, ALAC, OPUS, OGG, M4A, dan MP3), serta fitur Pocket Lock.
- **DSP 32-bit Float & Parametric EQ**: Pipeline pemrosesan audio 32-bit float dengan 10-Band Parametric EQ (TDF-II), Auto-Preamp, Soft Limiter (`-0.5 dBFS`), ReplayGain, Stereo Balance, dan IEM Crossfeed.
- **Dukungan USB DAC**: Output USB DAC terintegrasi di aplikasi beserta skrip utilitas pendamping pada `tools/rovadap_usb_dac.py` (`tools/README_USB_DAC.md`).
- **Streaming YouTube Music**: Integrasi klien InnerTube dengan cache hemat memori (`RGB_565` thumbnail & disk cache thumbnail 16 MB, cache stream audio 128 MB), kategori Home / New Releases / Charts, halaman Detail Album & Artis, Radio Auto-Queue, tab Pustaka akun, serta mekanisme fallback untuk pemutaran lagu bertanda usia 17+.

## Catatan Status `v1.0.0-beta`

- Untuk masuk ke akun YouTube Music, disarankan menggunakan opsi **Tempel Cookie** bila login via WebView mengalami kendala pada perangkat tertentu.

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
