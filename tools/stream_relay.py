#!/usr/bin/env python3
"""LinkCast 多会话中继:循环接受连接,每个连接的码流单独落盘,供 ffprobe 逐会话分析。"""
import glob
import os
import socket
import struct
import sys

PREFIX = sys.argv[1] if len(sys.argv) > 1 else "/tmp/relay"

existing = glob.glob(PREFIX + "_*.h264")
index = len(existing) + 1

def read_exact(conn, n):
    buf = b""
    while len(buf) < n:
        d = conn.recv(n - len(buf))
        if not d:
            raise ConnectionError("eof")
        buf += d
    return buf


srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("0.0.0.0", 28900))
srv.listen(1)
print(f"listening on 28900, files -> {PREFIX}_N.h264 (next: {index})", flush=True)

while True:
    conn, addr = srv.accept()
    out_path = f"{PREFIX}_{index}.h264"
    index += 1
    print(f"[{out_path}] client: {addr}", flush=True)
    f = open(out_path, "wb")
    total = 0
    frames = 0
    header_ok = None
    try:
        hdr = read_exact(conn, 8)  # "LTV1" + u16 w + u16 h
        if hdr[:4] == b"LTV1":
            w, h = struct.unpack(">HH", hdr[4:8])
            header_ok = (w, h)
            print(f"[{out_path}] header: {w}x{h}", flush=True)
        else:
            print(f"[{out_path}] BAD header: {hdr[:8].hex()}", flush=True)
        buf = b""
        while True:
            while len(buf) < 4:
                d = conn.recv(65536)
                if not d:
                    raise ConnectionError("eof")
                buf += d
            (length,) = struct.unpack(">I", buf[:4])
            buf = buf[4:]
            while len(buf) < length:
                d = conn.recv(65536)
                if not d:
                    raise ConnectionError("eof")
                buf += d
            au, buf = buf[:length], buf[length:]
            f.write(au)
            total += length
            frames += 1
            if frames % 60 == 0:
                f.flush()
                print(f"[{out_path}] frames={frames} bytes={total}", flush=True)
    except Exception as e:
        print(f"[{out_path}] end: {e}, frames={frames}, bytes={total}", flush=True)
    finally:
        f.close()
        conn.close()
