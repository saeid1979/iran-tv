// Cloudflare Worker (free plan): CORS + HTTPS proxy for HLS streams, for personal use.
export default {
  async fetch(req) {
    const u = new URL(req.url);
    const t = u.searchParams.get('u');
    const cors = { 'Access-Control-Allow-Origin': '*' };
    if (req.method === 'OPTIONS')
      return new Response(null, { headers: { ...cors, 'Access-Control-Allow-Headers': '*' } });
    if (!t || !/^https?:\/\//i.test(t)) return new Response('missing u', { status: 400, headers: cors });
    const hdr = { 'User-Agent': u.searchParams.get('ua') || 'Mozilla/5.0' };
    const ref = u.searchParams.get('r');
    if (ref) hdr['Referer'] = ref;
    const r = await fetch(t, { headers: hdr });
    const ct = r.headers.get('content-type') || '';
    if (t.includes('.m3u8') || ct.includes('mpegurl')) {
      const base = new URL(t), self = u.origin + u.pathname;
      const extra = (ref ? '&r=' + encodeURIComponent(ref) : '') + (u.searchParams.get('ua') ? '&ua=' + encodeURIComponent(u.searchParams.get('ua')) : '');
      const rw = x => self + '?u=' + encodeURIComponent(new URL(x, base).href) + extra;
      const txt = (await r.text()).split('\n').map(l => {
        l = l.trim();
        if (!l) return l;
        if (l.startsWith('#')) return l.replace(/URI="([^"]+)"/g, (m, p) => 'URI="' + rw(p) + '"');
        return rw(l);
      }).join('\n');
      return new Response(txt, { headers: { ...cors, 'content-type': 'application/vnd.apple.mpegurl' } });
    }
    const h = new Headers(r.headers);
    h.set('Access-Control-Allow-Origin', '*');
    return new Response(r.body, { status: r.status, headers: h });
  }
};
