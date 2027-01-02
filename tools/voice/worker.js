// Ретранслятор голоса: один Durable Object на соединение. Только порт 443 и сети 34.x / 35.x.
import { connect } from 'cloudflare:sockets';
import { DurableObject } from 'cloudflare:workers';

export class Voice extends DurableObject {
  async fetch(req) {
    const ip = new URL(req.url).searchParams.get('ip');
    const tcp = connect({ hostname: ip, port: 443 });
    const [client, ws] = Object.values(new WebSocketPair());
    ws.binaryType = 'arraybuffer';
    ws.accept();
    const out = tcp.writable.getWriter();
    let fromPhone = 0, toServer = 0, fromServer = 0, last = Date.now(), done = false;
    const line = () => `от телефона ${fromPhone}, серверу ${toServer}, от сервера ${fromServer}`;
    const stats = () => {
      if (Date.now() - last < 2000) return;
      last = Date.now();
      console.log('voice ход: ' + line());
      try { ws.send(line()); } catch { /* закрыт */ }
    };
    const end = (why) => {
      if (done) return;
      done = true;
      console.log(`voice итог: ${line()}, ${why}`);
      try { ws.close(1000, why.slice(0, 40)); } catch { /* уже закрыт */ }
      tcp.close().catch(() => {});
    };
    ws.addEventListener('message', (e) => {
      const d = new Uint8Array(e.data);
      fromPhone += d.length;
      out.write(d).then(() => { toServer += d.length; }, (x) => end('запись: ' + x.message));
      stats();
    });
    ws.addEventListener('close', () => end('закрыл телефон'));
    tcp.readable
      .pipeTo(new WritableStream({ write(c) { fromServer += c.byteLength; ws.send(c); stats(); } }))
      .then(() => end('закрыл сервер'), (x) => end('чтение: ' + x.message));
    return new Response(null, { status: 101, webSocket: client });
  }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const ip = url.searchParams.get('ip') || '';
    if (url.pathname !== '/voice' || req.headers.get('upgrade') !== 'websocket' || !/^3[45](\.\d{1,3}){3}$/.test(ip)) {
      return new Response('hydra voice');
    }
    return env.VOICE.get(env.VOICE.newUniqueId(), { locationHint: 'weur' }).fetch(req);
  },
};
