#!/usr/bin/env python3
"""Decode a Frostbyte raw log (raw.bin.gz, or the copy in Download/Frostbyte) into CSVs: accel.csv, gyro.csv, pressure.csv, gps.csv.

Usage: raw_to_csv.py ski-raw-2026-12-20-0900.bin.gz [more of the same day.bin.gz ...] [out_dir]
Format: see core/src/main/kotlin/dev/skitracker/core/RawLog.kt
"""
import csv, os, struct, sys, zlib

MAGIC, VERSION = 0x534B5257, 1


def main(paths, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    files = {}
    for path in paths:
        one(path, out_dir, files)
    for f, _ in files.values():
        f.close()


def one(path, out_dir, files):

    def w(name, header):
        if name not in files:
            f = open(os.path.join(out_dir, name), "w", newline="")
            c = csv.writer(f)
            c.writerow(header)
            files[name] = (f, c)
        return files[name][1]

    # Decompress incrementally so a file cut short (recording killed) still yields what was written.
    with open(path, "rb") as f:
        d, parts = zlib.decompressobj(16 + zlib.MAX_WBITS), []
        try:
            while chunk := f.read(256):
                parts.append(d.decompress(chunk))
        except zlib.error:
            print("damaged from here on; keeping what came before")
        data = b"".join(parts)
    if len(data) < 8 or struct.unpack(">ii", data[:8]) != (MAGIC, VERSION):
        print(f"{path}: not a raw ski log (or unsupported version)")
        return
    i, n = 8, 0
    while i < len(data):
        t = data[i]
        try:
            if t in (1, 2):
                ts, x, y, z = struct.unpack_from(">qfff", data, i + 1); i += 21
                w("accel.csv" if t == 1 else "gyro.csv", ["t_us", "x", "y", "z"]).writerow([ts, x, y, z])
            elif t == 3:
                ts, p = struct.unpack_from(">qf", data, i + 1); i += 13
                w("pressure.csv", ["t_us", "hpa"]).writerow([ts, p])
            elif t == 4:
                rec = struct.unpack_from(">qddfffff", data, i + 1); i += 45
                w("gps.csv", ["t_us", "lat", "lon", "alt_m", "speed_mps", "acc_m", "vacc_m", "bearing"]).writerow(rec)
            else:
                print(f"unknown record type {t} at byte {i}; keeping what came before")
                break
        except struct.error:
            break  # truncated last record
        n += 1
    print(f"{n} records -> {out_dir}: {', '.join(sorted(files))}")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    args = sys.argv[1:]
    out = args.pop() if len(args) > 1 and not os.path.isfile(args[-1]) else os.path.splitext(os.path.splitext(args[0])[0])[0]
    main(args, out)
