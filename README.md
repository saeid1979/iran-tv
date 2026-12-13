# iran-tv

پخش‌کننده‌ی وب شبکه‌های تلویزیونی بر پایه‌ی لیست‌های عمومی iptv-org.

## پراکسی محلی (برای کانال‌هایی که در مرورگر باز نمی‌شوند)
1. `proxy.py` را دانلود کن و با `python proxy.py` اجرا کن (پنجره باز بماند).
2. این لینک را باز کن: https://saeid1979.github.io/iran-tv/?proxy=http://localhost:8787
3. حالا «لیست دلخواه» و کانال‌های CORS-دار هم از مرورگر پخش می‌شوند.

## زیرنویس فارسی زنده
1. `pip install faster-whisper deep-translator numpy` و نصب بودن ffmpeg.
2. `python subs.py` (مدل سریع‌تر: `python subs.py --model base`).
3. در سایت کانال را انتخاب کن، زبان صدا را بزن و «زیرنویس فارسی» را روشن کن.
