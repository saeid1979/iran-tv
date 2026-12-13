"""پراکسی محلی برای پخش‌کننده‌ی تلویزیون (فقط Python، بدون نصب چیز اضافه).

اجرا:   python proxy.py
بعد در مرورگر این لینک را یک بار باز کن:
   https://saeid1979.github.io/iran-tv/?proxy=http://localhost:8787

این برنامه فقط روی کامپیوتر خودت اجرا می‌شود (127.0.0.1) و چیزی روی اینترنت باز نمی‌کند.
کار آن: درخواست را با IP خودت می‌گیرد و مشکل CORS / http را برطرف می‌کند.
"""
import sys
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 8787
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
            head = seg.read(512)
            if 'text/html' in ct or head.lstrip()[:1] == b'<':
                return {'ok': False, 'reason': 'به‌جای ویدیو صفحه‌ی HTML داد'}
            return {'ok': True, 'reason': 'ok'}
        return {'ok': False, 'reason': 'ساختار لیست پیچیده'}
    except urllib.error.HTTPError as e:
        return {'ok': False, 'reason': 'HTTP %d' % e.code}
    except Exception as e:
        return {'ok': False, 'reason': 'خطای اتصال'}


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
        q = urllib.parse.urlparse(self.path)
        p = urllib.parse.parse_qs(q.query)
        t = (p.get('u') or [''])[0]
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
                        import re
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


if __name__ == '__main__':
    srv = ThreadingHTTPServer(('127.0.0.1', PORT), H)
    print('Proxy running on http://localhost:%d  (Ctrl+C to stop)' % PORT)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        sys.exit(0)
