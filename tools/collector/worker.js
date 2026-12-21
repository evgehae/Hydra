// Сборщик опыта Гидры: Cloudflare Worker + KV. Хранит анонимные отчёты, IP отправителя НЕ сохраняется.
// Развёртывание: см. README.md в этой папке.
const ALLOWED = ['v', 'id', 'ts', 'app', 'android', 'vendor', 'tv', 'settings', 'priors', 'ai'];

export default {
  async fetch(req, env) {
    const url = new URL(req.url);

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

    return new Response('hydra collector', { status: 404 });
  },
};
