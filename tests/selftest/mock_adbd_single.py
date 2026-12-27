#!/usr/bin/env python3
"""Mock adbd for JVM verification of SelfAdb (NOT a real device test).

Implements CNXN / AUTH (RSA SHA1 signature + Android RSAPublicKey struct) /
OPEN / OKAY / WRTE / CLSE, shell streams, and sync push.
"""
import base64, hashlib, os, socket, struct, sys, threading, time
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives.asymmetric.rsa import RSAPublicNumbers

CNXN, AUTH, OPEN, OKAY, CLSE, WRTE, STLS = 0x4e584e43, 0x48545541, 0x4e45504f, 0x59414b4f, 0x45534c43, 0x45545257, 0x534c5453

state = {
    'pub': None,
    'pub_count': 0,
    'sig_count': 0,
    'pushed': {},
    'log': b'JKC_LAUNCH_START\r\nsdk=29 mock\r\n',
    'errors': [],
    'stress_opens': 0,
    'host_maxdata': 0,
    'wrte_sizes': [],
}

STRESS_DEVICE = b'MOCK-HUAWEI'
STRESS_W, STRESS_H = 1080, 2336
STRESS_PTS = 123456
STRESS_FRAME_LEN = 700000
STRESS_FRAME = bytes((i * 13 + 7) & 0xff for i in range(STRESS_FRAME_LEN))
STRESS_HEADER = (b'\x00' + STRESS_DEVICE.ljust(64, b'\x00')
                 + struct.pack('>HH', STRESS_W, STRESS_H))
STRESS_FRAME_HEADER = struct.pack('>QI', STRESS_PTS, STRESS_FRAME_LEN)


def recv_exact(s, n):
    buf = b''
    while len(buf) < n:
        d = s.recv(n - len(buf))
        if not d:
            raise EOFError
        buf += d
    return buf


def recv_pkt(s):
    h = recv_exact(s, 24)
    cmd, a0, a1, ln, crc, magic = struct.unpack('<6I', h)
    if (cmd ^ 0xffffffff) != magic:
        raise ValueError('bad magic')
    data = recv_exact(s, ln) if ln else b''
    return cmd, a0, a1, data


def send_pkt(s, cmd, a0, a1, data=b''):
    crc = sum(data) & 0xffffffff
    s.sendall(struct.pack('<6I', cmd, a0, a1, len(data), crc, cmd ^ 0xffffffff) + data)


def decode_and_verify_pub(payload):
    assert payload.endswith(b'\0'), 'public key payload must end with NUL'
    b64 = payload[:-1]
    raw = base64.b64decode(b64, validate=True)
    assert len(raw) == 524, len(raw)
    words, n0inv, mod_le, rr_le, exp = struct.unpack('<II256s256sI', raw)
    assert words == 64, words
    assert exp in (3, 65537), exp
    n = int.from_bytes(mod_le, 'little')
    rr = int.from_bytes(rr_le, 'little')
    r32 = 1 << 32
    exp_n0inv = (r32 - pow(n % r32, -1, r32)) % r32
    assert n0inv == exp_n0inv, ('n0inv mismatch', hex(n0inv), hex(exp_n0inv))
    assert rr == pow(2, 4096, n), 'rr mismatch'
    pub = RSAPublicNumbers(exp, n).public_key()
    return pub, n


def verify_sig(pub, token, sig):
    pub.verify(sig, token, padding.PKCS1v15(), hashes.SHA1())


def handle_auth(s, token_holder):
    """Returns pub key to use for connection."""
    pub = state['pub']
    token = os.urandom(20)
    send_pkt(s, AUTH, 1, 0, token)
    cmd, a0, a1, data = recv_pkt(s)
    first_token = token
    first_sig = None
    if cmd == AUTH and a0 == 2:
        first_sig = data
        if pub is not None:
            try:
                verify_sig(pub, token, data)
            except Exception as e:
                state['errors'].append('sig auth failed: %r' % (e,))
                pub = None
            else:
                state['sig_count'] += 1
                send_pkt(s, CNXN, 0x01000001, 1024 * 1024, b'device::mock-sig\0')
                return pub
    # pubkey flow: server sends a new token, host replies with public key
    token2 = os.urandom(20)
    send_pkt(s, AUTH, 1, 0, token2)
    cmd, a0, a1, data = recv_pkt(s)
    if not (cmd == AUTH and a0 == 3):
        raise ValueError('expected AUTH_RSAPUBLICKEY, got cmd=%x a0=%d' % (cmd, a0))
    pub2, n = decode_and_verify_pub(data)
    if first_sig is not None:
        try:
            verify_sig(pub2, first_token, first_sig)
        except Exception as e:
            state['errors'].append('uploaded pubkey does not verify first signature: %r' % (e,))
    state['pub'] = pub2
    state['pub_count'] += 1
    send_pkt(s, CNXN, 0x01000001, 1024 * 1024, b'device::mock-pub\0')
    return pub2


class Stream:
    def __init__(self, host_id, remote_id, service):
        self.host_id = host_id
        self.remote_id = remote_id
        self.service = service
        self.queue = []
        self.waiting_ack = False
        self.close_after = False
        self.closed = False
        self.sync_buf = bytearray()
        self.sync_done = False


def shell_output(cmd):
    cmd = cmd.strip()
    if cmd == 'echo JKC_AUTH_OK':
        return b'JKC_AUTH_OK\r\n', True
    if cmd.startswith('echo JKC_PROBE; cat '):
        rest = cmd[len('echo JKC_PROBE; cat '):]
        path = rest.split(' ', 1)[0]
        data = state['pushed'].get(path, b'')
        return (b'JKC_PROBE\r\n' + str(len(data)).encode() + b'\r\nJKC_PROBE_END\r\n'), True
    if cmd.startswith('echo JKC_PROBE'):
        return (b'JKC_PROBE\r\n-rw-r--r-- 1 shell shell 26952 /data/local/tmp/jkc_remote.dex\r\n'
                b'-rwxr-xr-x 1 root shell 30000 /system/bin/app_process\r\nJKC_PROBE_END\r\n'), True
    if cmd.startswith('cat /data/local/tmp/jkc_remote.log'):
        return state['log'], True
    if cmd == 'server-log':
        return b'JKC_MARKER_SHELL\r\nJKC_FAKE_SERVER line2\r\n', False
    if cmd == 'echo JKC_SECOND':
        return b'JKC_SECOND\r\n', True
    if cmd.startswith('cat ') and 'jkc_remote.dex' in cmd:
        path = cmd.split()[1]
        data = state['pushed'].get(path, b'')
        return (str(len(data)) + '\r\n').encode(), True
    return ('mock-shell:' + cmd + '\r\n').encode(), True


def pump(st, sock, conn):
    if st.waiting_ack or st.closed:
        return
    if st.queue:
        data = st.queue.pop(0)
        st.waiting_ack = True
        if st.service == 'localabstract:jkc_stress':
            state['wrte_sizes'].append(len(data))
        send_pkt(sock, WRTE, st.remote_id, st.host_id, data)
    elif st.close_after:
        st.closed = True
        send_pkt(sock, CLSE, st.remote_id, st.host_id)


def handle_sync_data(st, data, sock, conn):
    st.sync_buf.extend(data)
    buf = st.sync_buf
    redirect = None
    while len(buf) >= 8:
        ident = bytes(buf[:4])
        ln = struct.unpack('<I', buf[4:8])[0]
        if ident == b'SEND':
            if len(buf) < 8 + ln:
                break
            spec = bytes(buf[8:8 + ln]).decode('utf-8')
            del buf[:8 + ln]
            st.remote_path = spec.rsplit(',', 1)[0]
            st.sync_file = bytearray()
        elif ident == b'DATA':
            if len(buf) < 8 + ln:
                break
            st.sync_file.extend(buf[8:8 + ln])
            del buf[:8 + ln]
        elif ident == b'DONE':
            del buf[:8]
            path = getattr(st, 'remote_path', '/data/local/tmp/jkc_remote.dex')
            state['pushed'][path] = bytes(getattr(st, 'sync_file', b''))
            st.queue.append(b'OKAY' + struct.pack('<I', 0))
            st.sync_done = True
            pump(st, sock, conn)
            return
        else:
            state['errors'].append('unknown sync id %r' % ident)
            return


def handle_conn(sock, idx):
    st = None
    try:
        cmd, a0, a1, data = recv_pkt(sock)
        if cmd != CNXN:
            raise ValueError('first packet not CNXN: %x' % cmd)
        if state.get('host_maxdata', 0) == 0:
            state['host_maxdata'] = a1
        pub = handle_auth(sock, st)
        streams = {}
        next_remote = 100
        while True:
            cmd, a0, a1, data = recv_pkt(sock)
            if cmd == OPEN:
                host_id = a0
                remote_id = next_remote
                next_remote += 1
                service = data.rstrip(b'\0').decode('utf-8', 'replace')
                s = Stream(host_id, remote_id, service)
                streams[host_id] = s
                send_pkt(sock, OKAY, remote_id, host_id)
                if service.startswith('shell:'):
                    out, close_after = shell_output(service[6:])
                    s.queue.append(out)
                    s.close_after = close_after
                    if not close_after:
                        # long stream: keep open, send output now
                        pass
                    pump(s, sock, handle_conn)
                elif service == 'sync:':
                    pass
                elif service == 'localabstract:jkc_stress':
                    # 大流压力：先开第一条流发送模拟大帧，第二条流保持静默。
                    state['stress_opens'] += 1
                    if state['stress_opens'] == 1:
                        blob = (STRESS_HEADER + STRESS_FRAME_HEADER + STRESS_FRAME
                                + STRESS_FRAME_HEADER + STRESS_FRAME)
                        # v0.25：模拟 Android 10 adbd 1MB maxdata，按 300KB WRTE 分片（>旧 256KB 上限）
                        step = 300 * 1024
                        for i in range(0, len(blob), step):
                            s.queue.append(blob[i:i + step])
                        pump(s, sock, handle_conn)
                    # second OPEN = control placeholder, accept and keep silent
                else:
                    s.queue.append(b'unknown service\r\n')
                    s.close_after = True
                    pump(s, sock, handle_conn)
            elif cmd == WRTE:
                host_id = a0
                s = streams.get(host_id)
                if s is not None:
                    send_pkt(sock, OKAY, s.remote_id, host_id)
                    if s.service == 'sync:':
                        handle_sync_data(s, data, sock, handle_conn)
            elif cmd == OKAY:
                host_id = a0
                s = streams.get(host_id)
                if s is not None:
                    s.waiting_ack = False
                    pump(s, sock, handle_conn)
            elif cmd == CLSE:
                host_id = a0
                s = streams.get(host_id)
                if s is not None:
                    s.closed = True
                    streams.pop(host_id, None)
        return
    except EOFError:
        pass
    except Exception as e:
        state['errors'].append('conn %d: %r' % (idx, e))
    finally:
        try:
            sock.close()
        except Exception:
            pass


def main():
    port = int(sys.argv[1])
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(('127.0.0.1', port))
    srv.listen(5)
    srv.settimeout(25)
    print('MOCK_READY %d' % port, flush=True)
    count = 0
    end = time.time() + 30
    while time.time() < end:
        try:
            c, _ = srv.accept()
        except socket.timeout:
            break
        count += 1
        t = threading.Thread(target=handle_conn, args=(c, count), daemon=True)
        t.start()
        if count >= 1:
            # wait a little for both connections to complete their work
            time.sleep(2.5)
            break
    print('MOCK_STATE ' + repr({
        'pub_count': state['pub_count'],
        'sig_count': state['sig_count'],
        'pushed': {k: len(v) for k, v in state['pushed'].items()},
        'pushed_sha': {k: hashlib.sha256(v).hexdigest() for k, v in state['pushed'].items()},
        'stress_opens': state.get('stress_opens', 0),
        'host_maxdata': state.get('host_maxdata', 0),
        'wrte_sizes': state.get('wrte_sizes', []),
        'errors': state['errors'],
    }), flush=True)


if __name__ == '__main__':
    main()