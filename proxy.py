"""JavidTv — جاوید تیوی
پراکسی/رله‌ی محلی برای پخش‌کننده‌ی تلویزیون (فقط Python، بدون نصب چیز اضافه).

اجرا:   python proxy.py
بعد در مرورگر این لینک را یک بار باز کن:
   https://saeid1979.github.io/iran-tv/?proxy=http://localhost:8787
یا (بهتر) خود برنامه را از همین پراکسی باز کن:  http://localhost:8787/

حالت موبایل روی همان وای‌فای:  python proxy.py --lan   (آدرس را روی صفحه چاپ می‌کند)

این برنامه فقط روی کامپیوتر خودت اجرا می‌شود (127.0.0.1) و چیزی روی اینترنت باز نمی‌کند.
کار آن: درخواست را با IP خودت می‌گیرد و مشکل CORS / http را برطرف می‌کند.
"""
import ipaddress
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 8787
HERE = os.path.dirname(os.path.abspath(__file__))
LAN_ONLY_PRIVATE = False
STATIC = {
    'index.html': 'text/html; charset=utf-8',
    'manifest.webmanifest': 'application/manifest+json',
    'sw.js': 'application/javascript',
    'icon-192.png': 'image/png',
    'icon-512.png': 'image/png',
    'icon.svg': 'image/svg+xml',
}
UA = 'Mozilla/5.0'


def _open(url, hdr, rng=None, timeout=8):
    h = dict(hdr)
    if rng:
        h['Range'] = rng
    return urllib.request.urlopen(urllib.request.Request(url, headers=h), timeout=timeout)


def check_stream(t, hdr):
    """بررسی می‌کند که از این کامپیوتر واقعاً می‌شود ویدیو گرفت (لیست + اولین تکه‌ی ویدیو)."""
    import json as _json
    try:
        cur = t
        body = ''
        for _ in range(4):  # لیست اصلی -> لیست کیفیت -> ...
            r = _open(cur, hdr, timeout=12)
            body = r.read(300000).decode('utf-8', 'replace')
            if not body.lstrip().startswith('#EXTM3U'):
                return {'ok': False, 'reason': 'فایل M3U8 معتبر نیست'}
            lines = [l.strip() for l in body.splitlines() if l.strip() and not l.startswith('#')]
            if not lines:
                return {'ok': False, 'reason': 'لیست خالی'}
            nxt = urllib.parse.urljoin(cur, lines[0])
            if '#EXT-X-STREAM-INF' in body:
                cur = nxt
                continue
            seg = _open(nxt, hdr, timeout=12)
            ct = (seg.headers.get('Content-Type') or '').lower()
            head = seg.read(65536)
            if len(head) < 1000:
                return {'ok': False, 'reason': 'تکه خالی'}
            if 'text/html' in ct or head.lstrip()[:1] == b'<':
                return {'ok': False, 'reason': 'به‌جای ویدیو صفحه‌ی HTML داد'}
            return {'ok': True, 'reason': 'ok'}
        return {'ok': False, 'reason': 'ساختار لیست پیچیده'}
    except urllib.error.HTTPError as e:
        return {'ok': False, 'reason': 'HTTP %d' % e.code}
    except Exception as e:
        return {'ok': False, 'reason': 'خطای اتصال'}


# ---------- رله‌ی ffmpeg: استریم را مثل VLC می‌گیرد و به شکل HLS سازگار با مرورگر می‌دهد ----------
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time

RELAY = {'proc': None, 'dir': None, 'id': 0, 'err': []}
RELAY_LOCK = threading.Lock()


def relay_stop():
    with RELAY_LOCK:
        p, d = RELAY['proc'], RELAY['dir']
        RELAY['proc'] = None
        RELAY['dir'] = None
    if p:
        try:
            p.kill()
        except Exception:
            pass
    if d:
        shutil.rmtree(d, ignore_errors=True)


def relay_start(url, ref, ua, base):
    relay_stop()
    d = tempfile.mkdtemp(prefix='irantv_')
    cmd = ['ffmpeg', '-loglevel', 'warning', '-nostdin']
    if ua:
        cmd += ['-user_agent', ua]
    if ref:
        cmd += ['-headers', 'Referer: %s\r\n' % ref]
    cmd += ['-reconnect', '1', '-reconnect_streamed', '1', '-reconnect_delay_max', '5',
            '-i', url, '-map', '0:v:0?', '-map', '0:a:0?',
            '-c:v', 'copy', '-c:a', 'aac', '-b:a', '128k',
            '-f', 'hls', '-hls_time', '4', '-hls_list_size', '6',
            '-hls_flags', 'delete_segments+omit_endlist+independent_segments',
            '-hls_segment_filename', os.path.join(d, 'seg%d.ts'),
            os.path.join(d, 'index.m3u8')]
    try:
        proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    except FileNotFoundError:
        shutil.rmtree(d, ignore_errors=True)
        return {'ok': False, 'reason': 'ffmpeg پیدا نشد. نصبش کن (ffmpeg -version).'}
    err = []

    def drain():
        for line in proc.stderr:
            t = line.decode('utf-8', 'replace').strip()
            err.append(t)
            print('[ffmpeg]', t, flush=True)

    threading.Thread(target=drain, daemon=True).start()
    with RELAY_LOCK:
        RELAY['proc'], RELAY['dir'] = proc, d
        RELAY['id'] += 1
        rid = RELAY['id']
    idx = os.path.join(d, 'index.m3u8')
    for _ in range(60):  # حداکثر ۳۰ ثانیه صبر
        if os.path.exists(idx) and os.path.getsize(idx) > 0 and any(
                f.endswith('.ts') for f in os.listdir(d)):
            return {'ok': True, 'url': '%s/relay/%d/index.m3u8' % (base, rid)}
        if proc.poll() is not None:
            break
        time.sleep(0.5)
    ended = proc.poll() is not None
    tail = ' | '.join(err[-4:])[:400]
    if tail:
        msg = ('ffmpeg متوقف شد: ' if ended else 'تا ۳۰ ثانیه هیچ تصویری نیامد؛ پیام ffmpeg: ') + tail
    else:
        msg = ('ffmpeg بدون پیام بسته شد' if ended else 'تا ۳۰ ثانیه هیچ تصویری از سرور نیامد (بدون پاسخ یا بسیار کند)')
    relay_stop()
    return {'ok': False, 'reason': msg}


def ffmpeg_check(url, ref, ua):
    """مثل رله: با خود ffmpeg چند ثانیه از استریم را می‌خواند. اگر خطا ندهد سالم است."""
    cmd = ['ffmpeg', '-loglevel', 'error', '-nostdin']
    if ua:
        cmd += ['-user_agent', ua]
    if ref:
        cmd += ['-headers', 'Referer: %s\r\n' % ref]
    cmd += ['-rw_timeout', '10000000', '-i', url, '-t', '3', '-map', '0:v:0?', '-map', '0:a:0?',
            '-c', 'copy', '-f', 'null', '-']
    try:
        r = subprocess.run(cmd, capture_output=True, timeout=25)
    except FileNotFoundError:
        return {'ok': False, 'reason': 'ffmpeg پیدا نشد'}
    except subprocess.TimeoutExpired:
        return {'ok': False, 'reason': 'تایم‌اوت (۲۵ ثانیه)'}
    if r.returncode == 0:
        return {'ok': True, 'reason': ''}
    lines = [l.strip() for l in r.stderr.decode('utf-8', 'replace').splitlines() if l.strip()]
    return {'ok': False, 'reason': (lines[-1] if lines else 'خطای ffmpeg')[:120]}


class H(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.0'

    def log_message(self, *a):
        pass

    def _cors(self):
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Access-Control-Allow-Headers', '*')
        self.send_header('Access-Control-Allow-Private-Network', 'true')

    def do_OPTIONS(self):
        self.send_response(204)
        self._cors()
        self.end_headers()

    def do_GET(self):
        if LAN_ONLY_PRIVATE:
            try:
                ip = ipaddress.ip_address(self.client_address[0].split('%')[0])
                if not (ip.is_private or ip.is_loopback):
                    self.send_response(403)
                    self.end_headers()
                    return
            except ValueError:
                pass
        q = urllib.parse.urlparse(self.path)
        p = urllib.parse.parse_qs(q.query)
        t = (p.get('u') or [''])[0]
        name = 'index.html' if q.path in ('/', '/app') else q.path.lstrip('/')
        if name in STATIC and not t:
            fp = os.path.join(HERE, name)
            if os.path.isfile(fp):
                with open(fp, 'rb') as f:
                    data = f.read()
                self.send_response(200)
                self._cors()
                self.send_header('Content-Type', STATIC[name])
                self.send_header('Cache-Control', 'no-cache')
                self.end_headers()
                self.wfile.write(data)
                return
        if q.path == '/relay/start':
            import json as _json
            t0 = (p.get('u') or [''])[0]
            if not t0.lower().startswith(('http://', 'https://')):
                res = {'ok': False, 'reason': 'آدرس نامعتبر'}
            else:
                res = relay_start(t0, (p.get('r') or [''])[0], (p.get('ua') or [''])[0],
                                  'http://' + self.headers.get('Host', 'localhost:%d' % PORT))
            self.send_response(200)
            self._cors()
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.end_headers()
            self.wfile.write(_json.dumps(res, ensure_ascii=False).encode('utf-8'))
            return
        if q.path == '/relay/stop':
            relay_stop()
            self.send_response(200)
            self._cors()
            self.end_headers()
            self.wfile.write(b'ok')
            return
        m = re.match(r'^/relay/(\d+)/([\w.\-]+)$', q.path)
        if m:
            d = RELAY['dir']
            fp = os.path.join(d, m.group(2)) if d and int(m.group(1)) == RELAY['id'] else None
            if not fp or not os.path.isfile(fp):
                self.send_response(404)
                self._cors()
                self.end_headers()
                return
            with open(fp, 'rb') as f:
                data = f.read()
            self.send_response(200)
            self._cors()
            self.send_header('Content-Type', 'application/vnd.apple.mpegurl' if fp.endswith('.m3u8') else 'video/mp2t')
            self.send_header('Cache-Control', 'no-cache')
            self.end_headers()
            self.wfile.write(data)
            return
        if q.path == '/fcheck' and t.lower().startswith(('http://', 'https://')):
            import json as _json
            res = _json.dumps(ffmpeg_check(t, (p.get('r') or [''])[0], (p.get('ua') or [''])[0]),
                              ensure_ascii=False).encode('utf-8')
            self.send_response(200)
            self._cors()
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.end_headers()
            self.wfile.write(res)
            return
        if q.path == '/check' and t.lower().startswith(('http://', 'https://')):
            import json as _json
            hdr = {'User-Agent': (p.get('ua') or [UA])[0]}
            if (p.get('r') or [''])[0]:
                hdr['Referer'] = p['r'][0]
            res = _json.dumps(check_stream(t, hdr), ensure_ascii=False).encode('utf-8')
            self.send_response(200)
            self._cors()
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.end_headers()
            self.wfile.write(res)
            return
        if not t.lower().startswith(('http://', 'https://')):
            self.send_response(200)
            self._cors()
            self.send_header('Content-Type', 'text/plain; charset=utf-8')
            self.end_headers()
            self.wfile.write(b'proxy OK')
            return
        ref = (p.get('r') or [''])[0]
        ua = (p.get('ua') or [UA])[0]
        hdr = {'User-Agent': ua}
        if ref:
            hdr['Referer'] = ref
        if self.headers.get('Range'):
            hdr['Range'] = self.headers['Range']
        try:
            r = urllib.request.urlopen(urllib.request.Request(t, headers=hdr), timeout=20)
            data_type = r.headers.get('Content-Type', '')
            if '.m3u8' in t.split('?')[0].lower() or 'mpegurl' in data_type.lower():
                txt = r.read().decode('utf-8', 'replace')
                self_base = 'http://%s/' % self.headers.get('Host', 'localhost:%d' % PORT)
                extra = ('&r=' + urllib.parse.quote(ref, safe='') if ref else '') + \
                        ('&ua=' + urllib.parse.quote(ua, safe='') if p.get('ua') else '')

                def rw(x):
                    return self_base + '?u=' + urllib.parse.quote(urllib.parse.urljoin(t, x), safe='') + extra

                out = []
                for line in txt.splitlines():
                    s = line.strip()
                    if not s:
                        out.append(line)
                    elif s.startswith('#'):
                        out.append(re.sub(r'URI="([^"]+)"', lambda m: 'URI="%s"' % rw(m.group(1)), s))
                    else:
                        out.append(rw(s))
                body = '\n'.join(out).encode('utf-8')
                self.send_response(200)
                self._cors()
                self.send_header('Content-Type', 'application/vnd.apple.mpegurl')
                self.end_headers()
                self.wfile.write(body)
            else:
                self.send_response(r.status)
                self._cors()
                if data_type:
                    self.send_header('Content-Type', data_type)
                self.end_headers()
                while True:
                    chunk = r.read(64 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except Exception as e:
            code = getattr(e, 'code', 502)
            try:
                self.send_response(code if isinstance(code, int) else 502)
                self._cors()
                self.end_headers()
            except Exception:
                pass


def _lan_ips():
    import socket
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(('10.255.255.255', 1))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    return sorted(ips)


if __name__ == '__main__':
    lan = '--lan' in sys.argv
    LAN_ONLY_PRIVATE = lan
    srv = ThreadingHTTPServer(('0.0.0.0' if lan else '127.0.0.1', PORT), H)
    print('=== JavidTv ===')
    print('Local:   http://localhost:%d/' % PORT)
    if lan:
        for ip in _lan_ips():
            print('Phone (same Wi-Fi):   http://%s:%d/' % (ip, PORT))
        print('Only devices on your home network (private IPs) are allowed. Do not use on public Wi-Fi.')
    print('Keep this window open. Ctrl+C to stop.')
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        relay_stop()
        sys.exit(0)
