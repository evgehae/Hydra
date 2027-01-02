import { connect } from 'cloudflare:sockets';
// Сборщик опыта Гидры: Cloudflare Worker + KV. Хранит анонимные отчёты, IP отправителя НЕ сохраняется.
// Развёртывание: см. README.md в этой папке.
const ALLOWED = ['v', 'id', 'ts', 'app', 'android', 'vendor', 'tv', 'settings', 'priors', 'ai'];

export default {
  async fetch(req, env) {
    const url = new URL(req.url);

    // Патч 165: голос ИИ. Только порт 443 и только сети 34.x / 35.x, это не открытый прокси.
    if (url.pathname === '/voice') {
      const ip = url.searchParams.get('ip') || '';
      if (req.headers.get('upgrade') !== 'websocket' || !/^3[45](\.\d{1,3}){3}$/.test(ip)) return new Response('not found', { status: 404 });
      const tcp = connect({ hostname: ip, port: 443 });
      const [client, ws] = Object.values(new WebSocketPair());
      ws.binaryType = 'arraybuffer';
      ws.accept();
      const out = tcp.writable.getWriter();
      // патч 168: счётчики для журнала Гидры
      let fromPhone = 0, toServer = 0, fromServer = 0, last = Date.now();
      const stats = () => {
        if (Date.now() - last < 2000) return;
        last = Date.now();
        try { ws.send(`от телефона ${fromPhone}, серверу ${toServer}, от сервера ${fromServer}`); } catch { /* закрыт */ }
      };
      const shut = (code, why) => { try { ws.close(code, why); } catch { /* уже закрыт */ } };
      ws.addEventListener('message', (e) => {
        const d = new Uint8Array(e.data);
        fromPhone += d.length;
        out.write(d).then(() => { toServer += d.length; }, (x) => shut(1011, ('запись: ' + x.message).slice(0, 40)));
        stats();
      });
      ws.addEventListener('close', () => { shut(1000, 'закрыто'); tcp.close().catch(() => {}); });
      tcp.readable.pipeTo(new WritableStream({ write(c) { fromServer += c.byteLength; ws.send(c); stats(); } }))
        .then(() => shut(1000, 'сервер закрыл соединение'), (x) => shut(1011, ('чтение: ' + x.message).slice(0, 40)));
      return new Response(null, { status: 101, webSocket: client });
    }

    // Патч 140: запасной путь регистрации WARP. Только два запроса регистрации, ничего не сохраняем.
    if (url.pathname.startsWith('/warp/')) {
      const path = url.pathname.slice(5);
      if (!/^\/v0a4471\/reg(\/[\w-]{1,64})?$/.test(path) || (req.method !== 'POST' && req.method !== 'PATCH'))
        return new Response('not found', { status: 404 });
      const body = await req.text();
      if (body.length > 4000) return new Response('too large', { status: 413 });
      const headers = {};
      for (const h of ['user-agent', 'cf-client-version', 'content-type', 'authorization']) {
        const v = req.headers.get(h);
        if (v) headers[h] = v;
      }
      const r = await fetch('https://api.cloudflareclient.com' + path, { method: req.method, headers, body });
      return new Response(r.body, { status: r.status, headers: { 'content-type': r.headers.get('content-type') || 'application/json' } });
    }
    if (req.method === 'POST' && url.pathname === '/v1/submit') {
      if ((+req.headers.get('content-length') || 0) > 262144) return new Response('too large', { status: 413 });
      let body;
      try { body = JSON.parse(await req.text()); } catch { return new Response('bad json', { status: 400 }); }
      if (body.v !== 1 || typeof body.id !== 'string' || body.id.length < 8 || body.id.length > 64) {
        return new Response('bad request', { status: 400 });
      }
      const day = new Date().toISOString().slice(0, 10);
      const key = `s:${day}:${body.id}`;
      if (await env.HYDRA_KV.get(key)) return new Response('ok (already today)');
      if (body.priors !== undefined && (typeof body.priors !== 'object' || body.priors === null || Array.isArray(body.priors))) return new Response('bad priors', { status: 400 });
      const clean = {};
      for (const k of ALLOWED) if (k in body) clean[k] = body[k];
      await env.HYDRA_KV.put(key, JSON.stringify(clean), { expirationTtl: 60 * 60 * 24 * 120 });
      return new Response('ok');
    }

    if (req.method === 'GET' && url.pathname === '/v1/export') {
      if (!env.EXPORT_TOKEN || req.headers.get('authorization') !== 'Bearer ' + env.EXPORT_TOKEN) return new Response('forbidden', { status: 403 });
      // ?day=2026-12-21 — один день (или префикс), ?days=14 — последние 14 дней (патч 112: для автоматической склейки в CI)
      const prefixes = [];
      const days = Math.min(Math.max(parseInt(url.searchParams.get('days') || '0', 10) || 0, 0), 31);
      if (days > 0) {
        for (let i = 0; i < days; i++) prefixes.push('s:' + new Date(Date.now() - i * 86400000).toISOString().slice(0, 10));
      } else {
        prefixes.push('s:' + (url.searchParams.get('day') || ''));
      }
      const out = [];
      for (const prefix of prefixes) {
        let cursor;
        do {
          const l = await env.HYDRA_KV.list({ prefix, cursor });
          for (const k of l.keys) {
            const v = await env.HYDRA_KV.get(k.name);
            if (v) { try { out.push(JSON.parse(v)); } catch { /* битая запись — пропускаем */ } }
          }
          cursor = l.list_complete ? undefined : l.cursor;
        } while (cursor);
      }
      return new Response(JSON.stringify(out), { headers: { 'content-type': 'application/json' } });
    }

    const authed = () => env.EXPORT_TOKEN && req.headers.get('authorization') === 'Bearer ' + env.EXPORT_TOKEN;

    // Отчёты о сбоях: не больше 3 в сутки с установки, хранятся 30 дней.
    if (req.method === 'POST' && url.pathname === '/v1/report') {
      const id = url.searchParams.get('id') || '';
      if (!/^[0-9a-f-]{8,64}$/i.test(id)) return new Response('bad id', { status: 400 });
      if ((+req.headers.get('content-length') || 0) > 700000) return new Response('too large', { status: 413 });
      const text = await req.text();
      if (!text.startsWith('Hydra')) return new Response('bad report', { status: 400 });
      const prefix = `r:${new Date().toISOString().slice(0, 10)}:${id}:`;
      if ((await env.HYDRA_KV.list({ prefix })).keys.length >= 3) return new Response('limit', { status: 429 });
      await env.HYDRA_KV.put(prefix + Date.now(), text.slice(0, 400000), { expirationTtl: 60 * 60 * 24 * 30 });
      return new Response('ok');
    }

    if (req.method === 'GET' && url.pathname === '/v1/reports') {
      if (!authed()) return new Response('forbidden', { status: 403 });
      const days = Math.min(Math.max(parseInt(url.searchParams.get('days') || '3', 10) || 3, 1), 30);
      const names = [];
      for (let i = 0; i < days; i++) {
        let cursor;
        do {
          const l = await env.HYDRA_KV.list({ prefix: 'r:' + new Date(Date.now() - i * 86400000).toISOString().slice(0, 10), cursor });
          for (const k of l.keys) names.push(k.name);
          cursor = l.list_complete ? undefined : l.cursor;
        } while (cursor);
      }
      // имя ключа кончается временем отправки: самые новые первыми
      const at = (s) => +s.slice(s.lastIndexOf(':') + 1) || 0;
      names.sort((a, b) => at(b) - at(a));
      let out = '';
      for (const name of names.slice(0, 200)) {
        const v = await env.HYDRA_KV.get(name);
        if (v) out += `\n===== ${name} =====\n${v}\n`;
        if (out.length > 6000000) break;
      }
      return new Response(out || 'отчётов нет\n', { headers: { 'content-type': 'text/plain; charset=utf-8' } });
    }

    // Обновления и база опыта из приватного репозитория. Нужен секрет GH_TOKEN (только чтение Contents).
    const gh = (path, accept, extra = {}) => fetch('https://api.github.com/repos/evgehae/Hydra/' + path,
      { headers: { ...(env.GH_TOKEN ? { authorization: 'Bearer ' + env.GH_TOKEN } : {}), accept, 'user-agent': 'hydra-collect' }, ...extra });

    if (req.method === 'GET') {
      // патч 144: запасной путь к списку DNS-серверов
      if (url.pathname === '/v1/providers') {
        const r = await gh('contents/dns-providers.json', 'application/vnd.github.raw+json');
        return new Response(r.body, { status: r.status, headers: { 'content-type': 'application/json' } });
      }
      if (url.pathname === '/v1/priors') {
        const r = await gh('contents/priors.json', 'application/vnd.github.raw+json');
        return new Response(r.body, { status: r.status, headers: { 'content-type': 'application/json' } });
      }
      if (url.pathname === '/v1/latest' || url.pathname === '/v1/apk') {
        const r = await gh('releases/latest', 'application/vnd.github+json');
        if (!r.ok) return new Response('github ' + r.status, { status: 502 });
        const rel = await r.json();
        const apk = (rel.assets || []).find(a => a.name.endsWith('.apk'));
        if (!apk) return new Response('no apk', { status: 404 });
        if (url.pathname === '/v1/latest') {
          return Response.json({ tag_name: rel.tag_name, name: rel.name, body: rel.body,
            assets: [{ name: apk.name, digest: apk.digest, browser_download_url: url.origin + '/v1/apk' }] });
        }
        let f = await gh('releases/assets/' + apk.id, 'application/octet-stream', { redirect: 'manual' });
        const loc = f.headers.get('location');
        if (loc) f = await fetch(loc);
        return new Response(f.body, { status: f.status, headers: { 'content-type': 'application/vnd.android.package-archive' } });
      }
    }

    return new Response('hydra collector', { status: 404 });
  },
};
