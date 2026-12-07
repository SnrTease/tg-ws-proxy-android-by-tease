"""Generate test vectors for the Kotlin port from the original Python proxy core.

Run from the repository root:  python android/tools/gen_test_vectors.py
Writes android/app/src/test/resources/vectors.json
"""
import hashlib
import json
import logging
import os
import random
import struct
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, ROOT)

from proxy import tg_ws_proxy as T  # noqa: E402
from proxy.bridge import MsgSplitter  # noqa: E402
from proxy.config import CFPROXY_DEFAULT_DOMAINS, _dd  # noqa: E402
from proxy.utils import DomainCensorFilter  # noqa: E402
from proxy._aes import Cipher, algorithms, modes  # noqa: E402

rnd = random.Random(1234)


def rb(n):
    return bytes(rnd.getrandbits(8) for _ in range(n))


def client_handshake(secret: bytes, tag: bytes, dc_idx: int) -> bytes:
    """Build a client obfuscated2 init the way Telegram clients do (dd-secret)."""
    while True:
        init = bytearray(rb(64))
        if init[0] != 0xEF and bytes(init[:4]) not in T.RESERVED_STARTS and init[4:8] != b'\0' * 4:
            break
    init[56:60] = tag
    init[60:62] = struct.pack('<h', dc_idx)
    key = hashlib.sha256(bytes(init[8:40]) + secret).digest()
    iv = bytes(init[40:56])
    enc = Cipher(algorithms.AES(key), modes.CTR(iv)).encryptor().update(bytes(init))
    out = bytes(init[:56]) + enc[56:64]
    return out


vectors = {"handshakes": [], "ctx": [], "domains": {}, "censor": [], "splitter": []}

tags = [T.PROTO_TAG_ABRIDGED, T.PROTO_TAG_INTERMEDIATE, T.PROTO_TAG_SECURE]
for i, (tag, dc_idx) in enumerate([(tags[0], 2), (tags[1], -4), (tags[2], 10002), (tags[2], -203), (tags[1], 5)]):
    secret = rb(16)
    hs = client_handshake(secret, tag, dc_idx)
    res = T._try_handshake(hs, secret)
    dc, is_media, proto_tag, prekey_iv = res
    vectors["handshakes"].append({
        "secret": secret.hex(), "handshake": hs.hex(),
        "dc": dc, "is_media": is_media, "tag": proto_tag.hex(), "prekey_iv": prekey_iv.hex(),
    })
    # wrong secret must fail
    bad = T._try_handshake(hs, rb(16))
    vectors["handshakes"][-1]["wrong_secret_result"] = None if bad is None else "match"

    relay_init = rb(64)
    ctx = T._build_crypto_ctx(prekey_iv, secret, relay_init)
    data = rb(300)
    vectors["ctx"].append({
        "prekey_iv": prekey_iv.hex(), "secret": secret.hex(), "relay_init": relay_init.hex(),
        "data": data.hex(),
        "clt_dec": ctx.clt_dec.update(data).hex(),
        "clt_enc": ctx.clt_enc.update(data).hex(),
        "tg_enc": ctx.tg_enc.update(data).hex(),
        "tg_dec": ctx.tg_dec.update(data).hex(),
    })

vectors["domains"] = {"encoded": ["virkgj.com", "zaftuzsftqdq.com", "ABCxyz-1.com", "plain.org"],
                      "decoded": [_dd(d) for d in ["virkgj.com", "zaftuzsftqdq.com", "ABCxyz-1.com", "plain.org"]],
                      "defaults": CFPROXY_DEFAULT_DOMAINS}

f = DomainCensorFilter()
for msg in ["[1.2.3.4:5] DC2 -> trying CF worker my.worker.example.workers.dev for 149.154.167.51",
            "kws2.web.telegram.org ok", "file proxy.log rotated", "CF domain abc.example.co.uk failed"]:
    rec = logging.LogRecord("x", logging.INFO, "", 0, msg, (), None)
    f.filter(rec)
    vectors["censor"].append({"in": msg, "out": rec.msg})

# splitter: build plaintext streams of packets and feed random chunkings
for proto in (T.PROTO_ABRIDGED_INT, T.PROTO_INTERMEDIATE_INT, T.PROTO_PADDED_INTERMEDIATE_INT):
    plain = b""
    for n in (4, 40, 508, 600, 1024):
        payload = rb(n)
        if proto == T.PROTO_ABRIDGED_INT:
            w = n // 4
            plain += (bytes([w]) if w < 0x7f else b'\x7f' + w.to_bytes(3, 'little')) + payload
        else:
            plain += struct.pack('<I', n) + payload
    cipher = bytes(b ^ 0x5A for b in plain)  # stand-in "ciphertext"
    chunks, pos = [], 0
    while pos < len(plain):
        k = rnd.randint(1, 700)
        chunks.append((pos, min(pos + k, len(plain))))
        pos += k
    sp = MsgSplitter(proto)
    out = []
    for a, b in chunks:
        out.append([p.hex() for p in sp.split(cipher[a:b], plain[a:b])])
    out.append([p.hex() for p in sp.flush()])
    vectors["splitter"].append({"proto": proto, "plain": plain.hex(), "cipher": cipher.hex(),
                                "chunks": chunks, "out": out})

dst = os.path.join(ROOT, "android", "app", "src", "test", "resources", "vectors.json")
with open(dst, "w") as fp:
    json.dump(vectors, fp, indent=1)
print("wrote", dst)
