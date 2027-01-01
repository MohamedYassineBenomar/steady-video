#!/usr/bin/env python3
"""Signs an APK with a key that never leaves this computer.

    python3 tools/sign_apk.py in.apk out.apk key.pem cert.pem

Replaces whatever signature in.apk has by an APK Signature Scheme v2 signature, which is all that
Android 7 and newer look at. Needs only Python and openssl, no Android tools. The format:
https://source.android.com/docs/security/features/apksigning/v2
"""
import hashlib
import struct
import subprocess
import sys

MAGIC = b"APK Sig Block 42"
V2 = 0x7109871A
PADDING = 0x42726577
RSA_SHA512 = 0x0104
CHUNK = 1 << 20


def prefixed(data):
    return struct.pack("<I", len(data)) + data


def parts(apk):
    """(entries, central directory, end record) of an APK, without its signature."""
    end = apk.rfind(b"PK\x05\x06")
    if end < 0 or end + 22 + struct.unpack_from("<H", apk, end + 20)[0] != len(apk):
        raise SystemExit("not an APK")
    size, start = struct.unpack_from("<II", apk, end + 12)
    if start + size != end or apk[start:start + 4] != b"PK\x01\x02":
        raise SystemExit("the APK's table of contents is not where it should be")
    entries = start
    if apk[start - 16:start] == MAGIC:
        length = struct.unpack_from("<Q", apk, start - 24)[0]
        entries = start - length - 8
        if struct.unpack_from("<Q", apk, entries)[0] != length:
            raise SystemExit("the old signature is damaged")
    return apk[:entries], apk[start:end], apk[end:]


def digest(*sections):
    """The digest of digests over pieces of one megabyte."""
    pieces = []
    for section in sections:
        for at in range(0, len(section), CHUNK):
            piece = section[at:at + CHUNK]
            pieces.append(hashlib.sha512(b"\xa5" + struct.pack("<I", len(piece)) + piece).digest())
    return hashlib.sha512(b"\x5a" + struct.pack("<I", len(pieces)) + b"".join(pieces)).digest()


def openssl(*args, data=b""):
    return subprocess.run(["openssl", *args], input=data, capture_output=True, check=True).stdout


def sign(apk, key, cert):
    entries, directory, end = parts(apk)
    # While signing, the end record points at where the signature goes.
    end = end[:16] + struct.pack("<I", len(entries)) + end[20:]
    content = digest(entries, directory, end)

    certificate = openssl("x509", "-in", cert, "-outform", "DER")
    public = openssl("pkey", "-in", key, "-pubout", "-outform", "DER")
    signed = (
        prefixed(prefixed(struct.pack("<I", RSA_SHA512) + prefixed(content)))
        + prefixed(prefixed(certificate))
        + prefixed(b"")
    )
    signature = openssl("dgst", "-sha512", "-sign", key, data=signed)
    signer = prefixed(signed) + prefixed(prefixed(struct.pack("<I", RSA_SHA512) + prefixed(signature))) + prefixed(public)
    value = prefixed(prefixed(signer))

    pairs = struct.pack("<QI", 4 + len(value), V2) + value
    # The whole block takes full pages of 4096 bytes.
    short = -(8 + len(pairs) + 8 + 16) % 4096
    if short:
        if short < 12:
            short += 4096
        pairs += struct.pack("<QI", short - 8, PADDING) + bytes(short - 12)
    size = struct.pack("<Q", len(pairs) + 8 + 16)
    block = size + pairs + size + MAGIC
    end = end[:16] + struct.pack("<I", len(entries) + len(block)) + end[20:]
    return entries + block + directory + end


def main():
    source, target, key, cert = sys.argv[1:5]
    with open(source, "rb") as f:
        apk = f.read()
    with open(target, "wb") as f:
        f.write(sign(apk, key, cert))


if __name__ == "__main__":
    main()
