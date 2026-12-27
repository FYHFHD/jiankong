import base64, hashlib, os, socket, struct, subprocess, sys, threading
from cryptography.hazmat.primitives.asymmetric import rsa, padding
from cryptography.hazmat.primitives import hashes

AUTH, CNXN = 0x48545541, 0x4e584e43
state = {'pub_count': 0, 'sig_fail': 0, 'rounds': [], 'errors': [], 'fps': []}

def rx(s, n):
    b = b''
    while len(b) < n:
        d = s.recv(n - len(b))
        if not d: raise EOFError
        b += d
    return b

def rp(s):
    cmd, a0, a1, ln, crc, magic = struct.unpack('<6I', rx(s, 24))
    assert (cmd ^ 0xffffffff) == magic
    return cmd, a0, a1, rx(s, ln) if ln else b''

def sp(s, cmd, a0, a1, data=b''):
    s.sendall(struct.pack('<6I', cmd, a0, a1, len(data), sum(data) & 0xffffffff, cmd ^ 0xffffffff) + data)

def decode_pub(payload):
    assert payload.endswith(b'\0')
    raw = base64.b64decode(payload[:-1], validate=True)
    assert len(raw) == 524, len(raw)
    words, n0inv, mod_le, rr_le, exp = struct.unpack('<II256s256sI', raw)
    assert words == 64 and exp in (3, 65537), (words, exp)
    n = int.from_bytes(mod_le, 'little')
    rr = int.from_bytes(rr_le, 'little')
    assert n0inv == ((1 << 32) - pow(n % (1 << 32), -1, 1 << 32)) % (1 << 32)
    assert rr == pow(2, 4096, n)
    return rsa.RSAPublicNumbers(exp, n).public_key(), n, raw

def handle(c, idx):
    try:
        hc, ha0, ha1, hd = rp(c)
        assert hc == CNXN and hd.startswith(b'host::jkc-simple'), hd[:30]
        token1 = os.urandom(20); sp(c, AUTH, 1, 0, token1)
        cmd, a0, a1, sig = rp(c)
        assert cmd == AUTH and a0 == 2, (hex(cmd), a0)
        state['sig_fail'] += 1   # 临时新 key，目标机不认识 → 必然走授权
        token2 = os.urandom(20); sp(c, AUTH, 1, 0, token2)
        cmd, a0, a1, pubpayload = rp(c)
        assert cmd == AUTH and a0 == 3, (hex(cmd), a0)
        pub, n, raw = decode_pub(pubpayload)
        pub.verify(sig, token1, padding.PKCS1v15(), hashes.SHA1())  # 签名必须与本次上传公钥匹配
        fp = hashlib.sha256(raw).hexdigest()[:12]
        state['fps'].append(fp); state['pub_count'] += 1; state['rounds'].append((idx, fp))
        sp(c, CNXN, 0x01000001, 1024 * 1024, b'device::mock-pub\0')
    except Exception as e:
        state['errors'].append('round %s: %r' % (idx, e))
    finally:
        try: c.close()
        except Exception: pass

srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(('127.0.0.1', 0)); port = srv.getsockname()[1]; srv.listen(8); srv.settimeout(20)
cp = sys.argv[1]; java = sys.argv[2]; rounds = int(sys.argv[3])
rcs = []
for i in range(rounds):
    t = threading.Thread(target=lambda: handle(*srv.accept()), daemon=True); t.start()
    p = subprocess.run([java, '-cp', cp, 'com.jkc.remote.simple.AuthCheck', '127.0.0.1', str(port)],
                       capture_output=True, text=True, timeout=30)
    out = (p.stdout + p.stderr).strip().replace('\n', ' | ')
    print('ROUND', i + 1, '>>', out)
    rcs.append(p.returncode == 0 and 'banner=device::mock-pub' in out and '每次连接都会重新弹一次' in out)
    t.join(5)
print('STATE', {'pub_count': state['pub_count'], 'sig_fail': state['sig_fail'], 'fps': state['fps'], 'errors': state['errors']})
ok = all(rcs) and state['pub_count'] == rounds and state['sig_fail'] == rounds and len(set(state['fps'])) == rounds and not state['errors']
print('FRESH_KEY_AUTH_TEST', 'PASS' if ok else 'FAIL')
sys.exit(0 if ok else 1)
