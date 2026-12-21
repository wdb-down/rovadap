#!/usr/bin/env python3
"""
RovaDAP PC USB Audio Receiver companion for Linux (PipeWire / PulseAudio).
Streams lossless desktop audio over Micro-USB via `adb reverse` using the 16-byte
"RDAP" handshake + raw interleaved PCM (float32le / s24le / s16le).
"""

import argparse
import os
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import time

DEFAULT_PORT = 48210
SINK_NAME = "rovadap_usb_dac"
SINK_DESC = "RovaDAP_USB_DAC"

FORMAT_TO_CODE = {
    "s16le": 1,
    "s24le": 2,
    "float32le": 3,
}

FORMAT_TO_PAREC = {
    "s16le": "s16le",
    "s24le": "s24le",
    "float32le": "float32le",
}


class CleanExit(Exception):
    pass


def run_cmd(cmd, check=True):
    return subprocess.run(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=check,
    )


def check_dependencies():
    missing = [tool for tool in ("adb", "pactl", "parec") if shutil.which(tool) is None]
    if missing:
        raise RuntimeError(
            f"Perintah berikut tidak ditemukan di PATH: {', '.join(missing)}. "
            "Pastikan android-tools-adb dan pulseaudio-utils / pipewire-pulse terpasang."
        )


def detect_adb_serial(explicit_serial):
    if explicit_serial:
        return explicit_serial
    res = run_cmd(["adb", "devices"], check=True)
    devices = []
    for line in res.stdout.splitlines()[1:]:
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    if not devices:
        raise RuntimeError(
            "Tidak ada perangkat Android berstatus 'device'. "
            "Hubungkan kabel USB dan aktifkan USB Debugging."
        )
    if len(devices) > 1:
        raise RuntimeError(
            f"Terdeteksi lebih dari satu perangkat ({', '.join(devices)}). "
            "Jalankan ulang dengan --serial <ID>."
        )
    return devices[0]


def get_default_sink():
    res = run_cmd(["pactl", "get-default-sink"], check=False)
    if res.returncode == 0 and res.stdout.strip():
        return res.stdout.strip()
    info = run_cmd(["pactl", "info"], check=False)
    for line in info.stdout.splitlines():
        if line.startswith("Default Sink:"):
            return line.split(":", 1)[1].strip()
    return None


def find_existing_rovadap_module_ids():
    res = run_cmd(["pactl", "list", "short", "modules"], check=False)
    ids = []
    for line in res.stdout.splitlines():
        cols = line.split("\t")
        if len(cols) >= 3 and "module-null-sink" in cols[1] and SINK_NAME in cols[2]:
            ids.append(cols[0].strip())
    return ids


def setup_virtual_sink(rate, set_default):
    prev_default = get_default_sink()
    for old_id in find_existing_rovadap_module_ids():
        run_cmd(["pactl", "unload-module", old_id], check=False)

    load_res = run_cmd(
        [
            "pactl",
            "load-module",
            "module-null-sink",
            f"sink_name={SINK_NAME}",
            f'sink_properties=device.description="{SINK_DESC}"',
            f"rate={rate}",
            "channels=2",
        ],
        check=True,
    )
    module_id = load_res.stdout.strip()
    if not module_id:
        raise RuntimeError("Gagal memuat module-null-sink di PulseAudio/PipeWire.")

    if set_default:
        run_cmd(["pactl", "set-default-sink", SINK_NAME], check=True)

    return module_id, prev_default


def build_rdap_header(sample_rate, channels, fmt):
    encoding_code = FORMAT_TO_CODE[fmt]
    return struct.pack(
        "<4sHHIHH",
        b"RDAP",
        1,
        channels,
        sample_rate,
        encoding_code,
        0,
    )


def terminate_process(proc):
    if proc is None or proc.poll() is not None:
        return
    try:
        proc.terminate()
        proc.wait(timeout=1.5)
    except Exception:
        try:
            proc.kill()
            proc.wait(timeout=1.0)
        except Exception:
            pass


def main():
    parser = argparse.ArgumentParser(
        description="RovaDAP PC USB Audio Receiver companion (PulseAudio/PipeWire -> adb reverse)"
    )
    parser.add_argument("--serial", help="Serial ADB perangkat (opsional jika hanya 1 perangkat)")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"Port TCP loopback (default: {DEFAULT_PORT})")
    parser.add_argument(
        "--format",
        choices=["float32le", "s24le", "s16le"],
        default="float32le",
        help="Format PCM stream (default: float32le)",
    )
    parser.add_argument(
        "--rate",
        type=int,
        choices=[44100, 48000, 96000],
        default=48000,
        help="Sample rate Hz (default: 48000)",
    )
    parser.add_argument(
        "--latency-msec",
        type=int,
        default=20,
        help="Target capture latency parec dalam ms (default: 20)",
    )
    parser.add_argument(
        "--set-default",
        dest="set_default",
        action="store_true",
        default=True,
        help="Set RovaDAP_USB_DAC sebagai default output PC (default: aktif)",
    )
    parser.add_argument(
        "--no-set-default",
        dest="set_default",
        action="store_false",
        help="Jangan ubah default output sink PC otomatis",
    )
    args = parser.parse_args()

    stop_requested = False

    def handle_signal(signum, _frame):
        nonlocal stop_requested
        stop_requested = True
        raise CleanExit(f"Signal {signum} diterima")

    signal.signal(signal.SIGINT, handle_signal)
    signal.signal(signal.SIGTERM, handle_signal)

    serial = None
    adb_reverse_active = False
    module_id = None
    prev_default_sink = None
    server_sock = None
    client_sock = None
    parec_proc = None

    try:
        check_dependencies()
        serial = detect_adb_serial(args.serial)
        print(f"[RovaDAP] Perangkat ADB: {serial}")

        run_cmd(["adb", "-s", serial, "reverse", "localabstract:rovadap_pcm", f"tcp:{args.port}"], check=True)
        adb_reverse_active = True
        print(f"[RovaDAP] adb reverse localabstract:rovadap_pcm tcp:{args.port} aktif")

        module_id, prev_default_sink = setup_virtual_sink(args.rate, args.set_default)
        print(
            f"[RovaDAP] Virtual sink '{SINK_DESC}' ({SINK_NAME}) dibuat (module={module_id}, "
            f"rate={args.rate} Hz, fmt={args.format})"
        )
        if args.set_default:
            print(f"[RovaDAP] Default sink PC diarahkan ke {SINK_NAME} (sebelumnya: {prev_default_sink or '-'})")
        else:
            print(f"[RovaDAP] Arahkan aplikasi PC ke '{SINK_DESC}' dari pengaturan suara / pavucontrol")

        server_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server_sock.bind(("127.0.0.1", args.port))
        server_sock.listen(1)
        server_sock.settimeout(0.5)

        header = build_rdap_header(args.rate, 2, args.format)
        parec_cmd = [
            "parec",
            f"--device={SINK_NAME}.monitor",
            f"--format={FORMAT_TO_PAREC[args.format]}",
            f"--rate={args.rate}",
            "--channels=2",
            f"--latency-msec={args.latency_msec}",
            "--raw",
        ]

        print(f"[RovaDAP] Menunggu koneksi dari RovaDAP di HP pada 127.0.0.1:{args.port} (Ctrl+C untuk berhenti)...")

        while not stop_requested:
            try:
                client_sock, addr = server_sock.accept()
            except socket.timeout:
                continue

            print(f"[RovaDAP] HP terhubung dari {addr[0]}:{addr[1]} — mengirim handshake RDAP & mulai streaming...")
            try:
                client_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                client_sock.sendall(header)

                parec_proc = subprocess.Popen(
                    parec_cmd,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    bufsize=0,
                )
                assert parec_proc.stdout is not None

                while not stop_requested:
                    chunk = parec_proc.stdout.read(4096)
                    if not chunk:
                        break
                    client_sock.sendall(chunk)
            except (BrokenPipeError, ConnectionResetError, OSError) as exc:
                if not stop_requested:
                    print(f"[RovaDAP] Koneksi HP terputus ({exc}). Menunggu sambungan ulang...")
            finally:
                terminate_process(parec_proc)
                parec_proc = None
                if client_sock is not None:
                    try:
                        client_sock.close()
                    except OSError:
                        pass
                    client_sock = None

    except CleanExit:
        print("\n[RovaDAP] Menghentikan streaming dan membersihkan konfigurasi...")
    except Exception as exc:
        print(f"[RovaDAP] Error: {exc}", file=sys.stderr)
        return 1
    finally:
        terminate_process(parec_proc)
        if client_sock is not None:
            try:
                client_sock.close()
            except OSError:
                pass
        if server_sock is not None:
            try:
                server_sock.close()
            except OSError:
                pass

        if args.set_default and prev_default_sink and prev_default_sink != SINK_NAME:
            run_cmd(["pactl", "set-default-sink", prev_default_sink], check=False)
            print(f"[RovaDAP] Default sink dikembalikan ke: {prev_default_sink}")

        if module_id:
            run_cmd(["pactl", "unload-module", module_id], check=False)
            print(f"[RovaDAP] Virtual sink module {module_id} di-unload")

        if adb_reverse_active and serial:
            run_cmd(["adb", "-s", serial, "reverse", "--remove", "localabstract:rovadap_pcm"], check=False)
            print("[RovaDAP] adb reverse localabstract:rovadap_pcm dihapus")

    return 0


if __name__ == "__main__":
    sys.exit(main())
