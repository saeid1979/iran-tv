"""زیرنویس فارسی زنده برای پخش‌کننده‌ی تلویزیون (اجرا روی کامپیوتر خودت).

نصب (یک بار، همه رایگان):
    pip install faster-whisper deep-translator numpy
    (و ffmpeg باید نصب باشد: در CMD بزن  ffmpeg -version)

اجرا:
    python subs.py                 # مدل small (دقت بهتر، کندتر)
    python subs.py --model base    # سریع‌تر، دقت کمتر
بار اول مدل دانلود می‌شود (small حدود ۴۶۰ مگابایت).

بعد در سایت یک کانال انتخاب کن، زبان صدا را مشخص کن و «زیرنویس فارسی» را بزن.

روش کار: ffmpeg صدای استریم را می‌گیرد، Whisper آن را به متن تبدیل می‌کند،
متن با مترجم رایگان گوگل (deep-translator) فارسی می‌شود و به سایت فرستاده می‌شود.
فقط روی 127.0.0.1 گوش می‌دهد. تأخیر معمولاً ۵ تا ۱۵ ثانیه است.
"""
import argparse
import json
import queue
import subprocess
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SR = 16000
CHUNK_SEC = 6

ARGS = None
cond = threading.Condition()
S = {'gen': 0, 'proc': None, 'events': [], 'next_id': 1}


def push(kind, text):
    with cond:
        S['events'].append({'id': S['next_id'], 'type': kind, 'text': text})
        S['next_id'] += 1
        S['events'] = S['events'][-100:]
        cond.notify_all()


def stop_session():
    with cond:
        S['gen'] += 1
        p = S['proc']
        S['proc'] = None
        cond.notify_all()
    if p:
        try:
            p.kill()
        except Exception:
            pass


def run_session(url, lang, ref, ua, gen):
    def alive():
        return S['gen'] == gen

    # ----- بارگذاری مدل و مترجم -----
    model = None
    tr = None
    if not ARGS.fake:
        try:
            import numpy as np  # noqa: F401
            from faster_whisper import WhisperModel
            from deep_translator import GoogleTranslator
        except ImportError as e:
            push('status', 'بسته نصب نیست: %s . اجرا کن: pip install faster-whisper deep-translator numpy' % e)
            return
        push('status', 'در حال بارگذاری مدل Whisper (بار اول دانلود می‌شود)…')
        try:
            model = WhisperModel(ARGS.model, device='cpu', compute_type='int8')
        except Exception as e:
            push('status', 'بارگذاری مدل شکست خورد: %s' % e)
            return
        tr = GoogleTranslator(source=lang, target='fa')
        if not alive():
            return

    # ----- ffmpeg -----
    ua = ua or ('Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
                '(KHTML, like Gecko) Chrome/124.0 Safari/537.36')
    cmd = ['ffmpeg', '-loglevel', 'error', '-nostdin', '-user_agent', ua]
    if ref:
        cmd += ['-headers', 'Referer: %s\r\n' % ref]
    cmd += ['-reconnect', '1', '-reconnect_streamed', '1', '-reconnect_delay_max', '5',
            '-i', url, '-vn', '-ac', '1', '-ar', str(SR), '-f', 's16le', '-']
    try:
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except FileNotFoundError:
        push('status', 'ffmpeg پیدا نشد. نصبش کن و در CMD بزن: ffmpeg -version')
        return
    S['proc'] = proc
    push('status', 'در حال گرفتن صدا…')

    err_lines = []

    def drain_err():
        for line in proc.stderr:
            err_lines.append(line.decode('utf-8', 'replace').strip())

    threading.Thread(target=drain_err, daemon=True).start()

    q = queue.Queue()

    def reader():
        size = SR * 2 * CHUNK_SEC
        while alive():
            buf = proc.stdout.read(size)
            if not buf or len(buf) < SR:  # پایان یا کمتر از ۰٫۵ ثانیه
                break
            q.put(buf)
        q.put(None)

    threading.Thread(target=reader, daemon=True).start()

    n = 0
    while alive():
        buf = q.get()
        # اگر عقب افتادیم، تکه‌های قدیمی را رد کن تا زنده بمانیم
        while buf is not None and q.qsize() > 2:
            buf = q.get()
        if buf is None:
            break
        try:
            if ARGS.fake:
                n += 1
                text = 'خط آزمایشی شماره %d' % n
            else:
                import numpy as np
                audio = np.frombuffer(buf, dtype=np.int16).astype(np.float32) / 32768.0
                segs, _ = model.transcribe(
                    audio, language=lang, beam_size=1, vad_filter=True,
                    condition_on_previous_text=False)
                parts = [s.text.strip() for s in segs if s.no_speech_prob < 0.6]
                src_text = ' '.join(p for p in parts if p).strip()
                if len(src_text) < 2:
                    continue
                try:
                    text = tr.translate(src_text) or src_text
                except Exception:
                    text = src_text  # اگر مترجم قطع بود، متن اصلی را نشان بده
            if alive():
                push('sub', text)
        except Exception as e:
            push('status', 'خطا در پردازش: %s' % e)
    if alive():
        msg = 'استریم تمام شد یا قطع شد.'
        if err_lines:
            msg += ' ffmpeg: ' + ' | '.join(err_lines[-3:])[:300]
        push('status', msg)


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _cors(self):
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Access-Control-Allow-Headers', '*')
        self.send_header('Access-Control-Allow-Private-Network', 'true')

    def _ok(self, body=b'ok', ctype='text/plain; charset=utf-8'):
        self.send_response(200)
        self._cors()
        self.send_header('Content-Type', ctype)
        self.end_headers()
        self.wfile.write(body)

    def do_OPTIONS(self):
        self.send_response(204)
        self._cors()
        self.end_headers()

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if u.path == '/start':
            url = (q.get('u') or [''])[0]
            lang = (q.get('lang') or ['en'])[0]
            if not url.lower().startswith(('http://', 'https://')) or lang not in ('en', 'es'):
                self.send_response(400)
                self._cors()
                self.end_headers()
                return
            stop_session()
            with cond:
                S['events'] = []
                gen = S['gen']
            threading.Thread(
                target=run_session,
                args=(url, lang, (q.get('r') or [''])[0], (q.get('ua') or [''])[0], gen),
                daemon=True).start()
            self._ok()
        elif u.path == '/stop':
            stop_session()
            self._ok()
        elif u.path == '/events':
            self.send_response(200)
            self._cors()
            self.send_header('Content-Type', 'text/event-stream')
            self.send_header('Cache-Control', 'no-cache')
            self.end_headers()
            try:
                last = int(self.headers.get('Last-Event-ID') or 0)
            except ValueError:
                last = 0
            with cond:
                gen = S['gen']
            try:
                while True:
                    with cond:
                        cond.wait_for(lambda: S['next_id'] - 1 > last or S['gen'] != gen, timeout=15)
                        new = [e for e in S['events'] if e['id'] > last]
                        changed = S['gen'] != gen
                    if changed:
                        break
                    if not new:
                        self.wfile.write(b': keepalive\n\n')
                    for e in new:
                        self.wfile.write(('id: %d\ndata: %s\n\n' % (e['id'], json.dumps(e, ensure_ascii=False))).encode('utf-8'))
                        last = e['id']
                    self.wfile.flush()
            except Exception:
                pass
        else:
            self._ok(b'subs OK')


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('--model', default='small', help='tiny / base / small / medium')
    ap.add_argument('--port', type=int, default=8788)
    ap.add_argument('--fake', action='store_true', help='فقط برای آزمایش خط به خط پیام ساختگی می‌فرستد')
    ARGS = ap.parse_args()
    srv = ThreadingHTTPServer(('127.0.0.1', ARGS.port), H)
    print('Subtitle helper running on http://localhost:%d  (Ctrl+C to stop)' % ARGS.port)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        stop_session()
        sys.exit(0)
