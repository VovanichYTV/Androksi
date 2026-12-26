"""Independent client for the opt-in loopback interoperability test."""
import hashlib
import os
import socket
import struct
import sys
import time

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes


def stream(material):
    key = hashlib.sha256(material[:32] + secret).digest()
    return Cipher(algorithms.AES(key), modes.CTR(material[32:])).encryptor()


def exactly(sock, size):
    remaining = size
    result = bytearray()
    while remaining:
        item = sock.recv(remaining)
        if not item:
            raise ConnectionError("Premature EOF")
        result.extend(item)
        remaining -= len(item)
    return bytes(result)


def check(dc):
    header = bytearray(os.urandom(64))
    header[0] = 0x75
    header[56:62] = struct.pack("<Ih", 0xdddddddd, dc)
    material = bytes(header[8:56])
    send = stream(material)
    receive = stream(material[::-1])
    header[56:] = send.update(bytes(header))[56:]
    msg = ((time.time_ns() << 32) // 1_000_000_000) & ~3
    nonce = os.urandom(16)
    payload = struct.pack("<IQQII", 44, 0, msg, 20, 0xbe7e8ef1) + nonce + os.urandom(4)
    with socket.create_connection(("127.0.0.1", port), timeout=12) as sock:
        sock.sendall(header + send.update(payload))
        size, = struct.unpack("<I", receive.update(exactly(sock, 4)))
        if not 64 <= size <= 4092:
            raise ValueError("Invalid response size")
        packet = receive.update(exactly(sock, size))
        if (packet[:8] != bytes(8) or packet[20:24] != struct.pack("<I", 0x05162463)
                or packet[24:40] != nonce):
            raise ValueError("Invalid resPQ response")
        print("Verified", dc)


port = int(sys.argv[1])
secret = bytes.fromhex(sys.stdin.readline().strip())
check(2)
check(-4)
