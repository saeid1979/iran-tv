"""پراکسی محلی برای پخش‌کننده‌ی تلویزیون (فقط Python، بدون نصب چیز اضافه).

اجرا:   python proxy.py
بعد در مرورگر این لینک را یک بار باز کن:
   https://saeid1979.github.io/iran-tv/?proxy=http://localhost:8787

این برنامه فقط روی کامپیوتر خودت اجرا می‌شود (127.0.0.1) و چیزی روی اینترنت باز نمی‌کند.
کار آن: درخواست را با IP خودت می‌گیرد و مشکل CORS / http را برطرف می‌کند.
"""
import sys
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 8787
UA = 'Mozilla/5.0'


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
