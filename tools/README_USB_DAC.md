# RovaDAP PC USB Audio Receiver (Linux PipeWire / PulseAudio)

Streaming audio lossless PCM dari PC Linux ke Redmi 4A (RovaDAP) lewat kabel Micro-USB menggunakan `adb reverse`, lalu diproses langsung oleh pipeline DSP 32-bit float RovaDAP (10-Band EQ, Crossfeed, Balance, Soft Limiter) ke jack 3,5 mm.

## Prasyarat di PC Linux
- `python3` (stdlib saja, tanpa `pip install`)
- `adb` (`android-tools-adb`)
- `pactl` & `parec` (`pulseaudio-utils` atau `pipewire-pulse`)

## Cara Pakai Cepat
1. Sambungkan Redmi 4A ke PC lewat kabel USB (USB Debugging aktif) dan colok earphone ke jack 3,5 mm.
2. Di RovaDAP, buka **USB DAC Mode (PC)** lalu tekan **Start USB Audio Receiver**.
3. Di terminal PC (`bash` maupun `fish`), jalankan:

```bash
python3 tools/rovadap_usb_dac.py
```

Jika ada lebih dari satu perangkat ADB yang terhubung:

```bash
python3 tools/rovadap_usb_dac.py --serial 84bed4301f644
```

## Opsi Tambahan
- `--format float32le|s24le|s16le` (default `float32le`)
- `--rate 48000|44100|96000` (default `48000`)
- `--port 48210` (sesuaikan dengan port di UI HP jika diubah)
- `--no-set-default` jika ingin memilih aplikasi tertentu saja ke sink **RovaDAP_USB_DAC** lewat `pavucontrol`

Tekan `Ctrl+C` di terminal PC untuk berhenti. Skrip otomatis mengembalikan default sink PC awal, menghapus virtual sink `rovadap_usb_dac`, dan menghapus `adb reverse`.

## Troubleshooting Singkat
- **HP masih `Waiting for PC`:** Pastikan skrip PC sudah berjalan dan nomor port sama (`48210`). Cek juga `adb -s <serial> reverse --list`.
- **Suara tidak keluar meski status `STREAMING LIVE`:** Pastikan default output di PC mengarah ke `RovaDAP_USB_DAC` (cek `pactl get-default-sink` atau `pavucontrol`) dan volume media di HP tidak 0.
- **Crackling saat menonton video:** Pilih profil latensi **Balanced 100ms** atau **Stable 160ms** di layar USB Receiver RovaDAP, atau naikkan `--latency-msec 30` pada skrip PC.
