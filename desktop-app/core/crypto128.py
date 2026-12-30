"""Zero-dependency 128-bit AES-CTR + HMAC-SHA256 + RFC 3526 DH session cipher."""

from __future__ import annotations

import base64
import hashlib
import hmac
import secrets

# RFC 3526 2048-bit MODP Group 14 prime
_DH_P = int(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1"
    "29024E088A67CC74020BBEA63B139B22514A08798E3404DD"
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245"
    "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D"
    "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
    "83655D23DCA3AD961C62F356208552BB9ED529077096966D"
    "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9"
    "DE2BCBF6955817183995497CEA956AE515D2261898FA0510"
    "15728E5A8AACAA68FFFFFFFFFFFFFFFF",
    16,
)
_DH_G = 2

# Standard FIPS 197 AES S-box
_SBOX = (
    0x63, 0x7C, 0x77, 0x7B, 0xF2, 0x6B, 0x6F, 0xC5, 0x30, 0x01, 0x67, 0x2B, 0xFE, 0xD7, 0xAB, 0x76,
    0xCA, 0x82, 0xC9, 0x7D, 0xFA, 0x59, 0x47, 0xF0, 0xAD, 0xD4, 0xA2, 0xAF, 0x9C, 0xA4, 0x72, 0xC0,
    0xB7, 0xFD, 0x93, 0x26, 0x36, 0x3F, 0xF7, 0xCC, 0x34, 0xA5, 0xE5, 0xF1, 0x71, 0xD8, 0x31, 0x15,
    0x04, 0xC7, 0x23, 0xC3, 0x18, 0x96, 0x05, 0x9A, 0x07, 0x12, 0x80, 0xE2, 0xEB, 0x27, 0xB2, 0x75,
    0x09, 0x83, 0x2C, 0x1A, 0x1B, 0x6E, 0x5A, 0xA0, 0x52, 0x3B, 0xD6, 0xB3, 0x29, 0xE3, 0x2F, 0x84,
    0x53, 0xD1, 0x00, 0xED, 0x20, 0xFC, 0xB1, 0x5B, 0x6A, 0xCB, 0xBE, 0x39, 0x4A, 0x4C, 0x58, 0xCF,
    0xD0, 0xEF, 0xAA, 0xFB, 0x43, 0x4D, 0x33, 0x85, 0x45, 0xF9, 0x02, 0x7F, 0x50, 0x3C, 0x9F, 0xA8,
    0x51, 0xA3, 0x40, 0x8F, 0x92, 0x9D, 0x38, 0xF5, 0xBC, 0xB6, 0xDA, 0x21, 0x10, 0xFF, 0xF3, 0xD2,
    0xCD, 0x0C, 0x13, 0xEC, 0x5F, 0x97, 0x44, 0x17, 0xC4, 0xA7, 0x7E, 0x3D, 0x64, 0x5D, 0x19, 0x73,
    0x60, 0x81, 0x4F, 0xDC, 0x22, 0x2A, 0x90, 0x88, 0x46, 0xEE, 0xB8, 0x14, 0xDE, 0x5E, 0x0B, 0xDB,
    0xE0, 0x32, 0x3A, 0x0A, 0x49, 0x06, 0x24, 0x5C, 0xC2, 0xD3, 0xAC, 0x62, 0x91, 0x95, 0xE4, 0x79,
    0xE7, 0xC8, 0x37, 0x6D, 0x8D, 0xD5, 0x4E, 0xA9, 0x6C, 0x56, 0xF4, 0xEA, 0x65, 0x7A, 0xAE, 0x08,
    0xBA, 0x78, 0x25, 0x2E, 0x1C, 0xA6, 0xB4, 0xC6, 0xE8, 0xDD, 0x74, 0x1F, 0x4B, 0xBD, 0x8B, 0x8A,
    0x70, 0x3E, 0xB5, 0x66, 0x48, 0x03, 0xF6, 0x0E, 0x61, 0x35, 0x57, 0xB9, 0x86, 0xC1, 0x1D, 0x9E,
    0xE1, 0xF8, 0x98, 0x11, 0x69, 0xD9, 0x8E, 0x94, 0x9B, 0x1E, 0x87, 0xE9, 0xCE, 0x55, 0x28, 0xDF,
    0x8C, 0xA1, 0x89, 0x0D, 0xBF, 0xE6, 0x42, 0x68, 0x41, 0x99, 0x2D, 0x0F, 0xB0, 0x54, 0xBB, 0x16,
)
_RCON = (0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36)


def _xtime(a: int) -> int:
    return ((a << 1) ^ 0x1B) & 0xFF if (a & 0x80) else (a << 1)


def _expand_key_128(key: bytes) -> list[list[int]]:
    w = [list(key[i : i + 4]) for i in range(0, 16, 4)]
    for i in range(4, 44):
        temp = list(w[i - 1])
        if i % 4 == 0:
            temp = [_SBOX[temp[1]] ^ _RCON[i // 4 - 1], _SBOX[temp[2]], _SBOX[temp[3]], _SBOX[temp[0]]]
        w.append([w[i - 4][j] ^ temp[j] for j in range(4)])
    return [sum(w[r * 4 : r * 4 + 4], []) for r in range(11)]


def _aes128_block(block: bytes, round_keys: list[list[int]]) -> bytes:
    s = list(block)
    for j in range(16):
        s[j] ^= round_keys[0][j]

    for rnd in range(1, 11):
        # SubBytes + ShiftRows
        s = [
            _SBOX[s[0]], _SBOX[s[5]], _SBOX[s[10]], _SBOX[s[15]],
            _SBOX[s[4]], _SBOX[s[9]], _SBOX[s[14]], _SBOX[s[3]],
            _SBOX[s[8]], _SBOX[s[13]], _SBOX[s[2]], _SBOX[s[7]],
            _SBOX[s[12]], _SBOX[s[1]], _SBOX[s[6]], _SBOX[s[11]],
        ]
        if rnd < 10:
            # MixColumns
            for c in range(0, 16, 4):
                a0, a1, a2, a3 = s[c], s[c + 1], s[c + 2], s[c + 3]
                t = a0 ^ a1 ^ a2 ^ a3
                s[c] ^= t ^ _xtime(a0 ^ a1)
                s[c + 1] ^= t ^ _xtime(a1 ^ a2)
                s[c + 2] ^= t ^ _xtime(a2 ^ a3)
                s[c + 3] ^= t ^ _xtime(a3 ^ a0)
        rk = round_keys[rnd]
        for j in range(16):
            s[j] ^= rk[j]
    return bytes(s)


def _aes128_ctr(key: bytes, iv: bytes, data: bytes) -> bytes:
    rk = _expand_key_128(key)
    counter = int.from_bytes(iv, "big")
    out = bytearray(len(data))
    for off in range(0, len(data), 16):
        ks = _aes128_block(counter.to_bytes(16, "big"), rk)
        chunk = data[off : off + 16]
        for i, b in enumerate(chunk):
            out[off + i] = b ^ ks[i]
        counter = (counter + 1) & ((1 << 128) - 1)
    return bytes(out)


def generate_dh_keypair() -> tuple[int, int]:
    priv = int.from_bytes(secrets.token_bytes(32), "big") | 2
    pub = pow(_DH_G, priv, _DH_P)
    return priv, pub


class SessionCipher128:
    """128-bit AES-CTR + HMAC-SHA256 authenticated line cipher."""

    def __init__(self, aes_key: bytes, mac_key: bytes) -> None:
        self._aes_key = aes_key
        self._mac_key = mac_key

    @classmethod
    def from_dh(cls, my_priv: int, peer_pub_hex: str, salt_hex: str) -> "SessionCipher128":
        peer_pub = int(peer_pub_hex, 16)
        if not (1 < peer_pub < _DH_P - 1):
            raise ValueError("Invalid server DH public key")
        shared = pow(peer_pub, my_priv, _DH_P)
        shared_bytes = shared.to_bytes((shared.bit_length() + 7) // 8 or 1, "big")
        salt = bytes.fromhex(salt_hex)
        master = hashlib.sha256(shared_bytes + salt + b"HotspotBridge-128").digest()
        aes_key = master[:16]  # 128-bit AES key
        mac_key = hashlib.sha256(master + b"mac").digest()
        return cls(aes_key, mac_key)

    def encrypt_line(self, plaintext: str) -> bytes:
        iv = secrets.token_bytes(16)
        ct = _aes128_ctr(self._aes_key, iv, plaintext.encode("utf-8"))
        tag = hmac.new(self._mac_key, iv + ct, hashlib.sha256).digest()
        return base64.b64encode(iv + ct + tag) + b"\n"

    def decrypt_line(self, encoded_line: bytes) -> str:
        packet = base64.b64decode(encoded_line.strip())
        if len(packet) < 48:
            raise ValueError("Ciphertext packet too short")
        iv = packet[:16]
        ct = packet[16:-32]
        tag = packet[-32:]
        expected = hmac.new(self._mac_key, iv + ct, hashlib.sha256).digest()
        if not hmac.compare_digest(tag, expected):
            raise ValueError("HMAC verification failed (corrupted or tampered packet)")
        return _aes128_ctr(self._aes_key, iv, ct).decode("utf-8")

