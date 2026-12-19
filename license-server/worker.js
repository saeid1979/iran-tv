// JavidTv — سرور مجوز (Cloudflare Worker + KV، سطح رایگان)
// تنظیمات لازم در داشبورد Cloudflare:
//   KV namespace با نام متغیر:  LIC
//   Secret با نام:              ADMIN_TOKEN   (یک رمز طولانی که خودت انتخاب می‌کنی)
// پنل مدیریت:  https://<worker>.workers.dev/admin

const DAY = 86400000;
const TOKEN_DAYS = 3;           // اپ بدون اینترنت تا این‌قدر روز کار می‌کند
const ALPHA = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'Content-Type, Authorization',
  'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
};
const json = (o, status = 200) =>
  new Response(JSON.stringify(o), { status, headers: { 'Content-Type': 'application/json; charset=utf-8', ...CORS } });

// ---------- base64url ----------
const b64u = (buf) => {
  const b = new Uint8Array(buf);
  let s = '';
  for (const x of b) s += String.fromCharCode(x);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
};
const unb64u = (s) => {
  s = s.replace(/-/g, '+').replace(/_/g, '/');
  while (s.length % 4) s += '=';
  const bin = atob(s);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
};
const enc = (s) => new TextEncoder().encode(s);

// ---------- کلیدهای امضا ----------
async function getKeys(env, create = false) {
  let jwk = await env.LIC.get('signing_jwk', 'json');
  if (!jwk) {
    if (!create) return null;
    const kp = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
    jwk = await crypto.subtle.exportKey('jwk', kp.privateKey);
    await env.LIC.put('signing_jwk', JSON.stringify(jwk));
  }
  const priv = await crypto.subtle.importKey('jwk', jwk, { name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign']);
  const pubJwk = { kty: jwk.kty, crv: jwk.crv, x: jwk.x, y: jwk.y };
  const pub = await crypto.subtle.importKey('jwk', pubJwk, { name: 'ECDSA', namedCurve: 'P-256' }, true, ['verify']);
  const spki = b64u(await crypto.subtle.exportKey('spki', pub));
  return { priv, pub, spki };
}

// ---------- توکن: base64url("v1|KEY|DEVICE|tokenExp|licenseExp") + "." + base64url(امضا) ----------
async function makeToken(keys, key, device, licExp) {
  const e = Math.min(Date.now() + TOKEN_DAYS * DAY, licExp);
  const payload = ['v1', key, device, e, licExp].join('|');
  const p = b64u(enc(payload));
  const sig = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, keys.priv, enc(p));
  return { token: p + '.' + b64u(sig), exp: e };
}
async function readToken(keys, token) {
  try {
    const [p, s] = String(token).split('.');
    if (!p || !s) return null;
    const ok = await crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, keys.pub, unb64u(s), enc(p));
    if (!ok) return null;
    const [v, key, device, e, l] = new TextDecoder().decode(unb64u(p)).split('|');
    if (v !== 'v1') return null;
    return { key, device, e: +e, l: +l };
  } catch {
    return null;
  }
}

// ---------- ذخیره‌ی مجوزها ----------
const getLic = (env, key) => env.LIC.get('lic:' + key, 'json');
const putLic = (env, key, v) => env.LIC.put('lic:' + key, JSON.stringify(v));
const normKey = (k) => String(k || '').trim().toUpperCase().replace(/\s+/g, '');
function newKey() {
  const r = crypto.getRandomValues(new Uint8Array(12));
  const c = [...r].map((x) => ALPHA[x % ALPHA.length]).join('');
  return 'JVTV-' + c.slice(0, 4) + '-' + c.slice(4, 8) + '-' + c.slice(8, 12);
}
const validDevice = (d) => typeof d === 'string' && /^[A-Za-z0-9_-]{8,64}$/.test(d);

function licStatus(l) {
  if (!l) return 'کلید پیدا نشد';
  if (l.revoked) return 'این مجوز لغو شده است';
  if (Date.now() > l.expires) return 'مجوز منقضی شده است';
  return null;
}

// ---------- API کاربر ----------
async function activate(env, body) {
  const key = normKey(body.key);
  const dev = body.device;
  if (!validDevice(dev)) return json({ ok: false, reason: 'شناسه‌ی دستگاه نامعتبر' }, 400);
  const l = await getLic(env, key);
  const bad = licStatus(l);
  if (bad) return json({ ok: false, reason: bad }, 403);
  l.devices = l.devices || {};
  if (!l.devices[dev]) {
    if (Object.keys(l.devices).length >= l.maxDevices)
      return json({ ok: false, reason: 'تعداد دستگاه‌های مجاز این کلید پر شده است (' + l.maxDevices + ')' }, 403);
    l.devices[dev] = { name: String(body.name || '').slice(0, 40), first: Date.now() };
  }
  l.devices[dev].last = Date.now();
  await putLic(env, key, l);
  const keys = await getKeys(env);
  if (!keys) return json({ ok: false, reason: 'سرور هنوز راه‌اندازی نشده (/admin ← کلید امضا)' }, 503);
  const t = await makeToken(keys, key, dev, l.expires);
  return json({ ok: true, token: t.token, tokenExp: t.exp, licenseExp: l.expires, maxDevices: l.maxDevices });
}

async function check(env, body) {
  const keys = await getKeys(env);
  if (!keys) return json({ ok: false, reason: 'سرور هنوز راه‌اندازی نشده' }, 503);
  const t = await readToken(keys, body.token);
  if (!t) return json({ ok: false, reason: 'توکن نامعتبر' }, 403);
  const l = await getLic(env, t.key);
  const bad = licStatus(l);
  if (bad) return json({ ok: false, reason: bad }, 403);
  if (!l.devices || !l.devices[t.device]) return json({ ok: false, reason: 'این دستگاه از مجوز حذف شده است' }, 403);
  l.devices[t.device].last = Date.now();
  await putLic(env, t.key, l);
  const nt = await makeToken(keys, t.key, t.device, l.expires);
  return json({ ok: true, token: nt.token, tokenExp: nt.exp, licenseExp: l.expires });
}

async function channels(env, url) {
  const keys = await getKeys(env);
  const t = keys && (await readToken(keys, url.searchParams.get('token')));
  if (!t || Date.now() > t.e) return json({ ok: false, reason: 'توکن نامعتبر' }, 403);
  const l = await getLic(env, t.key);
  if (licStatus(l)) return json({ ok: false, reason: 'مجوز معتبر نیست' }, 403);
  const text = (await env.LIC.get('channels')) || '#EXTM3U\n';
  return new Response(text, { headers: { 'Content-Type': 'text/plain; charset=utf-8', ...CORS } });
}

// ---------- API مدیر ----------
async function admin(env, request, path) {
  const auth = (request.headers.get('Authorization') || '').replace(/^Bearer\s+/i, '');
  if (!env.ADMIN_TOKEN || auth !== env.ADMIN_TOKEN) return json({ ok: false, reason: 'رمز مدیر اشتباه است' }, 401);
  const body = request.method === 'POST' ? await request.json().catch(() => ({})) : {};

  if (path === '/admin/init') {
    const k = await getKeys(env, true);
    return json({ ok: true, publicKey: k.spki });
  }
  if (path === '/admin/create') {
    const days = Math.max(1, Math.min(3650, +body.days || 30));
    const maxDevices = Math.max(1, Math.min(10, +body.maxDevices || 1));
    const key = newKey();
    const l = { note: String(body.note || '').slice(0, 80), created: Date.now(), expires: Date.now() + days * DAY, maxDevices, devices: {}, revoked: false };
    await putLic(env, key, l);
    return json({ ok: true, key, expires: l.expires, maxDevices });
  }
  if (path === '/admin/list') {
    const out = [];
    let cursor;
    do {
      const r = await env.LIC.list({ prefix: 'lic:', cursor });
      for (const k of r.keys) {
        const l = await env.LIC.get(k.name, 'json');
        out.push({ key: k.name.slice(4), note: l.note, expires: l.expires, maxDevices: l.maxDevices,
          devices: Object.entries(l.devices || {}).map(([id, d]) => ({ id: id.slice(0, 8), name: d.name, last: d.last, ver: d.ver })),
          revoked: l.revoked });
      }
      cursor = r.list_complete ? undefined : r.cursor;
    } while (cursor && out.length < 500);
    return json({ ok: true, items: out });
  }
  if (['/admin/revoke', '/admin/extend', '/admin/reset', '/admin/maxdev'].includes(path)) {
    const key = normKey(body.key);
    const l = await getLic(env, key);
    if (!l) return json({ ok: false, reason: 'کلید پیدا نشد' }, 404);
    if (path === '/admin/revoke') l.revoked = body.revoked !== false;
    if (path === '/admin/extend') l.expires = Math.max(Date.now(), l.expires) + (+body.days || 30) * DAY;
    if (path === '/admin/reset') l.devices = {};
    if (path === '/admin/maxdev') l.maxDevices = Math.max(1, Math.min(10, +body.n || 3));
    await putLic(env, key, l);
    return json({ ok: true });
  }
  if (path === '/admin/app') {
    if (request.method === 'POST') {
      const v = String(body.version || '').trim().slice(0, 20);
      const u = String(body.url || '').trim().slice(0, 500);
      if (!v || !/^https?:\/\//.test(u)) return json({ ok: false, reason: 'نسخه و آدرس (http/https) لازم است' }, 400);
      await env.LIC.put('app', JSON.stringify({ version: v, url: u, notes: String(body.notes || '').slice(0, 300) }));
      return json({ ok: true });
    }
    return json({ ok: true, app: JSON.parse((await env.LIC.get('app')) || 'null') });
  }
  if (path === '/admin/channels') {
    if (request.method === 'POST') {
      await env.LIC.put('channels', String(body.text || ''));
      return json({ ok: true });
    }
    return json({ ok: true, text: (await env.LIC.get('channels')) || '' });
  }
  if (path === '/admin/msg') {
    if (request.method === 'POST') {
      const text = String(body.text || '').trim().slice(0, 400);
      if (!text) { await env.LIC.delete('msg'); return json({ ok: true, msg: null }); }
      const url = String(body.url || '').trim();
      if (url && !/^https?:\/\//.test(url)) return json({ ok: false, reason: 'آدرس باید با http یا https شروع شود' }, 400);
      const hours = Math.max(1, Math.min(720, +body.hours || 48));
      const msg = { id: String(Date.now()), text, url, until: Date.now() + hours * 3600000 };
      await env.LIC.put('msg', JSON.stringify(msg), { expirationTtl: hours * 3600 });
      return json({ ok: true, msg });
    }
    return json({ ok: true, msg: JSON.parse((await env.LIC.get('msg')) || 'null') });
  }
  if (path === '/admin/reports') {
    const dead = [], crash = [];
    for (const [prefix, arr] of [['dead:', dead], ['crash:', crash]]) {
      let cursor;
      do {
        const r = await env.LIC.list({ prefix, cursor });
        for (const k of r.keys) arr.push(await env.LIC.get(k.name, 'json'));
        cursor = r.list_complete ? undefined : r.cursor;
      } while (cursor && arr.length < 300);
    }
    dead.sort((a, b) => b.n - a.n);
    crash.sort((a, b) => b.at - a.at);
    return json({ ok: true, dead: dead.slice(0, 100), crash: crash.slice(0, 50) });
  }
  return json({ ok: false, reason: 'نامعتبر' }, 404);
}

const ADMIN_HTML = `<!doctype html><html lang="fa" dir="rtl"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>JavidTv — مدیریت مجوز</title>
<style>body{font-family:Tahoma,sans-serif;max-width:760px;margin:20px auto;padding:0 14px;background:#0b0d12;color:#eef}input,textarea,button{font:inherit;padding:10px;margin:4px 0;border-radius:8px;border:1px solid #333;background:#171b24;color:#eef}input,textarea{width:100%}button{cursor:pointer;background:#2b59c3;border:0}
.c{background:#12151c;border:1px solid #272d3b;border-radius:12px;padding:12px;margin:12px 0}code{direction:ltr;display:inline-block;background:#000;padding:2px 6px;border-radius:6px}table{width:100%;border-collapse:collapse;font-size:13px}td,th{border-bottom:1px solid #272d3b;padding:6px;text-align:right}.r{color:#f87171}</style>
<h2>🔑 JavidTv — مدیریت مجوز</h2>
<div class="c"><input id="tk" type="password" placeholder="رمز مدیر (ADMIN_TOKEN)"><button onclick="init()">۱) ساخت/نمایش کلید امضا (فقط بار اول)</button><div id="pk"></div></div>
<div class="c"><b>ساخت کلید جدید</b><input id="days" type="number" value="30" placeholder="روز"><input id="dev" type="number" value="1" placeholder="تعداد دستگاه"><input id="note" placeholder="یادداشت (اسم مشتری)"><button onclick="mk()">ساخت کلید</button><div id="nk"></div></div>
<div class="c" id="onl">…</div>
<div class="c"><b>کلیدها</b> <input id="sq" placeholder="جست‌وجو (کلید یا اسم مشتری)" oninput="ls()"><button onclick="ls()">بارگذاری لیست</button><div id="ls"></div></div>
<div class="c"><b>اعلان نسخه‌ی جدید اپ</b><input id="av" placeholder="شماره‌ی نسخه، مثلاً 1.12"><input id="au" placeholder="آدرس دانلود APK (https://...)"><input id="an" placeholder="توضیح کوتاه (اختیاری)"><button onclick="svapp()">ذخیره و اعلام</button><button onclick="ldapp()">خواندن</button><div id="am"></div></div>
<div class="c"><b>پیام فوری به همه‌ی مشتری‌ها</b><input id="mt" placeholder="متن پیام (خالی + ذخیره = حذف پیام)"><input id="mu" placeholder="لینک (اختیاری)"><input id="mh" type="number" value="48" placeholder="چند ساعت نمایش داده شود"><button onclick="svmsg()">ارسال</button> <span id="mm"></span></div>
<div class="c"><b>گزارش‌ها از مشتری‌ها</b> <button onclick="ldrep()">بارگذاری</button><div id="rp"></div></div>
<div class="c"><b>لیست کانال‌ها (M3U) برای کاربران دارای مجوز</b><textarea id="ch" rows="6" placeholder="#EXTM3U ..."></textarea><button onclick="ldch()">خواندن</button><button onclick="svch()">ذخیره</button><div id="chm"></div></div>
<script>
const $=i=>document.getElementById(i);
async function api(p,b){const r=await fetch(p,{method:b?'POST':'GET',headers:{'Authorization':'Bearer '+$('tk').value,'Content-Type':'application/json'},body:b?JSON.stringify(b):undefined});return r.json()}
async function init(){const j=await api('/admin/init',{});$('pk').innerHTML=j.ok?'کلید عمومی (برای من بفرست):<br><code style="word-break:break-all">'+j.publicKey+'</code>':'<span class=r>'+j.reason+'</span>'}
async function mk(){const j=await api('/admin/create',{days:+$('days').value,maxDevices:+$('dev').value,note:$('note').value});$('nk').innerHTML=j.ok?'کلید: <code>'+j.key+'</code> تا '+new Date(j.expires).toLocaleDateString('fa-IR'):'<span class=r>'+j.reason+'</span>'}
async function ls(){const j=await api('/admin/list');if(!j.ok){$('ls').innerHTML='<span class=r>'+j.reason+'</span>';return}
const NOW=Date.now(),ON=30*60*1000,ago=t=>{if(!t)return'—';const m=Math.round((NOW-t)/60000);return m<2?'همین الان':m<60?m+' دقیقه پیش':m<1440?Math.round(m/60)+' ساعت پیش':Math.round(m/1440)+' روز پیش'};
const onl=[];j.items.forEach(x=>x.devices.forEach(d=>{if(d.last&&NOW-d.last<ON)onl.push({k:x.key,note:x.note,d})}));
const E2=v=>String(v==null?'':v).replace(/[<>&]/g,c=>({'<':'&lt;','>':'&gt;','&':'&amp;'}[c]));
$('onl').innerHTML='<b>🟢 آنلاین در ۳۰ دقیقه‌ی اخیر: '+onl.length+' دستگاه</b> <small>(از '+j.items.length+' کلید؛ مجموع دستگاه‌های ثبت‌شده: '+j.items.reduce((a,x)=>a+x.devices.length,0)+')</small>'+(onl.length?'<table><tr><th>مشتری/کلید</th><th>دستگاه</th><th>نسخه</th><th>آخرین فعالیت</th></tr>'+onl.map(o=>'<tr><td>'+E2(o.note||o.k)+'</td><td>'+E2(o.d.name||o.d.id)+'</td><td>'+E2(o.d.ver||'')+'</td><td>'+ago(o.d.last)+'</td></tr>').join('')+'</table>':'');
$('ls').innerHTML='<table><tr><th>کلید</th><th>یادداشت</th><th>انقضا</th><th>دستگاه</th><th>آخرین استفاده</th><th></th></tr>'+j.items.filter(x=>!$('sq').value||(x.key+' '+(x.note||'')).toLowerCase().includes($('sq').value.toLowerCase())).map(x=>'<tr><td><code>'+x.key+'</code></td><td>'+(x.note||'')+'</td><td>'+new Date(x.expires).toLocaleDateString('fa-IR')+(x.revoked?' <span class=r>لغو</span>':'')+'</td><td>'+x.devices.length+'/'+x.maxDevices+'</td><td>'+(x.devices.reduce((m,d)=>Math.max(m,d.last||0),0)?new Date(x.devices.reduce((m,d)=>Math.max(m,d.last||0),0)).toLocaleString('fa-IR'):'—')+'</td><td><button onclick="act(\\'revoke\\',\\''+x.key+'\\','+(!x.revoked)+')">'+(x.revoked?'فعال':'لغو')+'</button><button onclick="act(\\'extend\\',\\''+x.key+'\\')">+۳۰ روز</button><button onclick="act(\\'maxdev\\',\\''+x.key+'\\')">ظرفیت…</button><button onclick="act(\\'reset\\',\\''+x.key+'\\')">ریست دستگاه‌ها</button></td></tr>').join('')+'</table>'}
async function act(a,k,v){let n=3;if(a==='maxdev'){const r=prompt('ظرفیت دستگاه (۱ تا ۱۰):','10');if(r===null)return;n=+r||3}await api('/admin/'+a,{key:k,revoked:v,days:30,n});ls()}
async function ldapp(){const j=await api('/admin/app');const a=j.app||{};$('av').value=a.version||'';$('au').value=a.url||'';$('an').value=a.notes||'';$('am').textContent=a.version?'نسخه‌ی فعلی اعلام‌شده: '+a.version:'چیزی ثبت نشده'}
async function svapp(){const j=await api('/admin/app',{version:$('av').value,url:$('au').value,notes:$('an').value});$('am').textContent=j.ok?'ذخیره شد':j.reason}
async function svmsg(){const j=await api('/admin/msg',{text:$('mt').value,url:$('mu').value,hours:+$('mh').value});$('mm').textContent=j.ok?(j.msg?'ارسال شد':'پیام حذف شد'):j.reason}
async function ldrep(){const j=await api('/admin/reports');if(!j.ok){$('rp').textContent=j.reason;return}
const e=s=>String(s==null?'':s).replace(/[<>&]/g,c=>({'<':'&lt;','>':'&gt;','&':'&amp;'}[c]));
$('rp').innerHTML='<b>کانال‌های خراب (بیشترین گزارش)</b><table><tr><th>اسم</th><th>چند دستگاه</th><th>دلیل</th><th>آدرس</th></tr>'+j.dead.map(d=>'<tr><td>'+e(d.name)+'</td><td>'+d.n+'</td><td>'+e(d.why)+'</td><td><code>'+e(d.url).slice(0,60)+'</code></td></tr>').join('')+'</table><b>کرش‌ها</b><table><tr><th>زمان</th><th>نسخه</th><th>مشتری</th><th>خطا</th></tr>'+j.crash.map(c=>'<tr><td>'+new Date(c.at).toLocaleString('fa-IR')+'</td><td>'+e(c.ver)+'</td><td>'+e(c.note)+'</td><td><code>'+e(c.stack).slice(0,160)+'</code></td></tr>').join('')+'</table>'}
async function ldch(){const j=await api('/admin/channels');$('ch').value=j.text||''}
async function svch(){const j=await api('/admin/channels',{text:$('ch').value});$('chm').textContent=j.ok?'ذخیره شد':j.reason}
</script></html>`;

// خلاصه‌ی هوشمند (Cloudflare Workers AI؛ لازم است در تنظیمات Worker یک Binding از نوع AI با نام AI اضافه شود. سهمیه‌ی رایگان دارد)
async function aiSummary(env, body) {
  const keys = await getKeys(env);
  if (!keys) return json({ ok: false, reason: 'سرور هنوز راه‌اندازی نشده' }, 503);
  const t = await readToken(keys, body.token);
  if (!t) return json({ ok: false, reason: 'توکن نامعتبر' }, 403);
  const l = await getLic(env, t.key);
  const bad = licStatus(l);
  if (bad) return json({ ok: false, reason: bad }, 403);
  if (!env.AI) return json({ ok: false, reason: 'هوش مصنوعی روی سرور فعال نیست (Binding با نام AI)' }, 503);
  const text = String(body.text || '').slice(-6000);
  if (text.length < 40) return json({ ok: false, reason: 'متن کافی نیست' }, 400);
  const day = new Date().toISOString().slice(0, 10);
  const rk = 'ai:' + t.key + ':' + day;
  const used = +((await env.LIC.get(rk)) || 0);
  if (used >= 30) return json({ ok: false, reason: 'سهمیه‌ی امروز تمام شد (۳۰ خلاصه در روز)' }, 429);
  await env.LIC.put(rk, String(used + 1), { expirationTtl: 172800 });
  const lang = { fa: 'Persian', en: 'English', es: 'Spanish' }[body.lang] || 'Persian';
  const out = await env.AI.run('@cf/meta/llama-3.1-8b-instruct', {
    messages: [
      { role: 'system', content: 'You summarize live TV subtitle transcripts. Write a short, clear summary in ' + lang + ' as 3-5 bullet points. Use only the given text. Do not invent facts.' },
      { role: 'user', content: text },
    ],
    max_tokens: 350,
  });
  return json({ ok: true, summary: String((out && (out.response || out.result)) || '').trim(), left: 29 - used });
}

// تشخیص گفتار ابری (Whisper روی Workers AI) برای زیرنویس دقیق و سریع
async function aiStt(env, body) {
  const a = await authToken(env, body.token);
  if (a.err) return a.err;
  if (!env.AI) return json({ ok: false, reason: 'هوش مصنوعی روی سرور فعال نیست (Binding با نام AI)' }, 503);
  const audio = String(body.audio || '');
  if (audio.length < 2000 || audio.length > 1500000) return json({ ok: false, reason: 'حجم صدا نامعتبر' }, 400);
  const input = { audio, task: 'transcribe', vad_filter: true };
  if (/^[a-z]{2,3}$/.test(body.lang || '')) input.language = body.lang;
  let out;
  try { out = await env.AI.run('@cf/openai/whisper-large-v3-turbo', input); }
  catch (e) { return json({ ok: false, reason: 'سهمیه یا خطای هوش مصنوعی: ' + String(e && e.message || e).slice(0, 120) }, 502); }
  const segs = ((out && out.segments) || []).filter(s => s && s.text && !(s.no_speech_prob > 0.6))
    .map(s => ({ t: +s.start || 0, e: +s.end || 0, text: String(s.text).trim() })).filter(s => s.text.length > 1);
  const lang = (out && out.transcription_info && out.transcription_info.language) || '';
  return json({ ok: true, lang, segs, text: String((out && out.text) || '').trim() });
}

async function aiTts(env, body, ctx) {
  const a = await authToken(env, body.token);
  if (a.err) return a.err;
  const lang = body.lang === 'es' ? 'es' : body.lang === 'en' ? 'en' : '';
  const text = String(body.text || '').trim();
  if (!lang || text.length < 1 || text.length > 80) return json({ ok: false, reason: 'ورودی نامعتبر' }, 400);
  const ck = new Request('https://tts.javidtv.cache/' + lang + '/' + encodeURIComponent(text.toLowerCase()));
  const hit = await caches.default.match(ck);
  if (hit) return new Response(hit.body, { status: 200, headers: { 'content-type': 'audio/mpeg', 'access-control-allow-origin': '*', 'x-cache': 'hit' } });
  if (!env.AI) return json({ ok: false, reason: 'AI فعال نیست' }, 503);
  let out;
  try { out = await env.AI.run(lang === 'es' ? '@cf/deepgram/aura-2-es' : '@cf/deepgram/aura-2-en', { text, encoding: 'mp3' }); }
  catch (e) { return json({ ok: false, reason: 'سهمیه یا خطا: ' + String(e && e.message || e).slice(0, 100) }, 502); }
  const buf = await new Response(out).arrayBuffer();
  if (!buf.byteLength) return json({ ok: false, reason: 'خروجی خالی' }, 502);
  const res = new Response(buf, { status: 200, headers: { 'content-type': 'audio/mpeg', 'cache-control': 'public, max-age=2592000', 'access-control-allow-origin': '*' } });
  if (ctx && ctx.waitUntil) ctx.waitUntil(caches.default.put(ck, res.clone()));
  return res;
}

// «آنلاین الان»: ضربان سبک؛ برای صرفه‌جویی در سهمیه‌ی نوشتن KV فقط اگر آخرین ثبت قدیمی‌تر از ۱۰ دقیقه باشد می‌نویسد
async function ping(env, body) {
  const a = await authToken(env, body.token);
  if (a.err) return a.err;
  const d = a.l.devices[a.t.device];
  const now = Date.now();
  const ver = String(body.v || '').slice(0, 12);
  if (!d.last || now - d.last > 10 * 60 * 1000 || (ver && d.ver !== ver)) {
    d.last = now; if (ver) d.ver = ver;
    await putLic(env, a.t.key, a.l);
  }
  return json({ ok: true });
}

// ---------- ابزارهای مشترک برای درخواست‌های دارای توکن ----------
async function authToken(env, token) {
  const keys = await getKeys(env);
  if (!keys) return { err: json({ ok: false, reason: 'سرور هنوز راه‌اندازی نشده' }, 503) };
  const t = await readToken(keys, token);
  if (!t) return { err: json({ ok: false, reason: 'توکن نامعتبر' }, 403) };
  const l = await getLic(env, t.key);
  const bad = licStatus(l);
  if (bad) return { err: json({ ok: false, reason: bad }, 403) };
  if (!l.devices || !l.devices[t.device]) return { err: json({ ok: false, reason: 'این دستگاه از مجوز حذف شده است' }, 403) };
  return { t, l };
}
const hash36 = (s) => { let h = 2166136261; for (let i = 0; i < s.length; i++) { h ^= s.charCodeAt(i); h = Math.imul(h, 16777619); } return (h >>> 0).toString(36); };

// همگام‌سازی علاقه‌مندی‌ها و «کانال‌های من» بین دستگاه‌های یک مجوز
async function sync(env, body) {
  const a = await authToken(env, body.token);
  if (a.err) return a.err;
  const k = 'sync:' + a.t.key;
  if (body.data === undefined) {
    const cur = await env.LIC.get(k, 'json');
    return json({ ok: true, data: cur ? cur.data : null, ts: cur ? cur.ts : 0 });
  }
  const str = JSON.stringify(body.data);
  if (str.length > 200000) return json({ ok: false, reason: 'حجم داده زیاد است' }, 413);
  const ts = Date.now();
  await env.LIC.put(k, JSON.stringify({ data: body.data, ts }));
  return json({ ok: true, ts });
}

// گزارش کانال خراب / کرش اپ (فقط با توکن معتبر)
async function report(env, body) {
  const a = await authToken(env, body.token);
  if (a.err) return a.err;
  const day = new Date().toISOString().slice(0, 10);
  if (body.type === 'dead') {
    const url = String(body.url || '').slice(0, 500);
    if (!/^https?:\/\//.test(url)) return json({ ok: false, reason: 'آدرس نامعتبر' }, 400);
    const k = 'dead:' + hash36(url);
    const cur = (await env.LIC.get(k, 'json')) || { url, name: String(body.name || '').slice(0, 80), n: 0, devs: [] };
    if (!cur.devs.includes(a.t.device)) {
      cur.devs = [...cur.devs.slice(-19), a.t.device];
      cur.n++;
      cur.why = String(body.why || '').slice(0, 120);
      cur.last = Date.now();
      await env.LIC.put(k, JSON.stringify(cur), { expirationTtl: 14 * 86400 });
    }
    return json({ ok: true });
  }
  if (body.type === 'crash') {
    await env.LIC.put('crash:' + a.t.device + ':' + day, JSON.stringify({ ver: String(body.ver || '').slice(0, 20), stack: String(body.stack || '').slice(0, 1800), note: (a.l.note || '').slice(0, 60), at: Date.now() }), { expirationTtl: 30 * 86400 });
    return json({ ok: true });
  }
  return json({ ok: false, reason: 'نوع نامعتبر' }, 400);
}

// ---------- جفت‌کردن تلویزیون با گوشی (ورود بدون تایپ کلید روی تلویزیون) ----------
const PAIR_HTML = `<!doctype html><html lang="fa" dir="rtl"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>JavidTv — فعال‌سازی تلویزیون</title>
<style>body{font-family:Tahoma,sans-serif;max-width:420px;margin:30px auto;padding:0 16px;background:#0b0d12;color:#eef}input,button{font:inherit;width:100%;padding:14px;margin:6px 0;border-radius:10px;border:1px solid #333;background:#171b24;color:#eef;direction:ltr;text-align:center}button{background:#4c3fd0;border:0;cursor:pointer}#m{margin-top:12px;line-height:1.8}</style>
<h2>📺 فعال‌سازی JavidTv روی تلویزیون</h2><p>کدی که روی تلویزیون می‌بینی و کلید فعال‌سازی‌ات را اینجا بنویس.</p>
<input id="c" inputmode="numeric" maxlength="6" placeholder="کد ۶ رقمی تلویزیون"><input id="k" placeholder="JVTV-XXXX-XXXX-XXXX" autocapitalize="characters"><button onclick="go()">فعال کن</button><div id="m"></div>
<script>async function go(){const m=document.getElementById('m');m.textContent='…';try{const r=await fetch('/pair/submit',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({code:document.getElementById('c').value.trim(),key:document.getElementById('k').value})});const j=await r.json();m.textContent=j.ok?'✅ انجام شد. تلویزیون چند ثانیه‌ی دیگر خودش باز می‌شود.':('❌ '+(j.reason||'خطا'))}catch(e){m.textContent='❌ اتصال برقرار نشد'}}</script></html>`;

async function pairNew(env, body) {
  if (!validDevice(body.device)) return json({ ok: false, reason: 'شناسه‌ی دستگاه نامعتبر' }, 400);
  const code = String(100000 + (crypto.getRandomValues(new Uint32Array(1))[0] % 900000));
  await env.LIC.put('pair:' + code, JSON.stringify({ device: body.device, name: String(body.name || 'TV').slice(0, 40), token: null }), { expirationTtl: 600 });
  return json({ ok: true, code });
}
async function pairSubmit(env, body) {
  const code = String(body.code || '').trim();
  const rec = await env.LIC.get('pair:' + code, 'json');
  if (!rec || rec.token) return json({ ok: false, reason: 'کد پیدا نشد یا منقضی شده است' }, 404);
  const r = await activate(env, { key: body.key, device: rec.device, name: rec.name });
  const j = await r.json();
  if (!j.ok) return json(j, r.status);
  rec.token = j.token;
  await env.LIC.put('pair:' + code, JSON.stringify(rec), { expirationTtl: 300 });
  return json({ ok: true });
}
async function pairStatus(env, url) {
  const code = String(url.searchParams.get('code') || '').trim();
  const rec = await env.LIC.get('pair:' + code, 'json');
  if (!rec) return json({ ok: false, reason: 'کد منقضی شده است' }, 404);
  if (!rec.token) return json({ ok: false, pending: true });
  await env.LIC.delete('pair:' + code);
  return json({ ok: true, token: rec.token });
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, '') || '/';
    if (request.method === 'OPTIONS') return new Response(null, { status: 204, headers: CORS });
    try {
      if (path === '/admin' && request.method === 'GET')
        return new Response(ADMIN_HTML, { headers: { 'Content-Type': 'text/html; charset=utf-8' } });
      if (path.startsWith('/admin/')) return await admin(env, request, path);
      if (path === '/activate' && request.method === 'POST') return await activate(env, await request.json().catch(() => ({})));
      if (path === '/check' && request.method === 'POST') return await check(env, await request.json().catch(() => ({})));
      if (path === '/ping' && request.method === 'POST') return await ping(env, await request.json().catch(() => ({})));
      if (path === '/ai/tts' && request.method === 'POST') return await aiTts(env, await request.json().catch(() => ({})), ctx);
      if (path === '/ai/stt' && request.method === 'POST') return await aiStt(env, await request.json().catch(() => ({})));
      if (path === '/sync' && request.method === 'POST') return await sync(env, await request.json().catch(() => ({})));
      if (path === '/report' && request.method === 'POST') return await report(env, await request.json().catch(() => ({})));
      if (path === '/msg') return json({ ok: true, msg: JSON.parse((await env.LIC.get('msg')) || 'null') });
      if (path === '/pair' && request.method === 'GET') return new Response(PAIR_HTML, { headers: { 'Content-Type': 'text/html; charset=utf-8' } });
      if (path === '/pair/new' && request.method === 'POST') return await pairNew(env, await request.json().catch(() => ({})));
      if (path === '/pair/submit' && request.method === 'POST') return await pairSubmit(env, await request.json().catch(() => ({})));
      if (path === '/pair/status') return await pairStatus(env, url);
      if (path === '/ai/summary' && request.method === 'POST') return await aiSummary(env, await request.json().catch(() => ({})));
      if (path === '/channels') return await channels(env, url);
      if (path === '/app') return json({ ok: true, app: JSON.parse((await env.LIC.get('app')) || 'null') });
      return json({ ok: true, service: 'JavidTv license' });
    } catch (e) {
      return json({ ok: false, reason: 'خطای سرور' }, 500);
    }
  },
};
