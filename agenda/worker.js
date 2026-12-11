/*  Upgrade Lab — Agenda da equipe (horarios.upgradelab.com.br)
 *  Worker separado do painel. Bindings (agenda/wrangler.toml):
 *    - PAINEL  -> service binding para o euler-catalog (login e recuperação de Euler/Luis/Richard)
 *    - AGENDA  -> Durable Object AgendaHub (SQLite): horários, contas de João/Sara, sessões, WebSocket
 *    - RESEND_API_KEY (segredo, opcional) -> e-mail de recuperação de João/Sara. MAIL_FROM opcional.
 *  Regras:
 *    - Euler, Luis, Richard: mesmo usuário e senha do painel.
 *    - João, Sara: conta só da agenda, criada no primeiro acesso (senha + e-mail de recuperação).
 *    - Todos veem a agenda de todos; cada um só cria/edita/apaga os PRÓPRIOS horários.
 *    - "Particular": a descrição só vai para o dono.
 *    - Janela: da hora atual até 24 h depois.
 */
import PAGE from './page.html';
import { ICON_180, ICON_192, ICON_512 } from '../worker/cliente-icons.js';

const PEOPLE = [
  { id: 'euler',   n: 'Euler',   c: '#2bb0a6', painel: true },
  { id: 'luis',    n: 'Luis',    c: '#f5a623', painel: true },
  { id: 'richard', n: 'Richard', c: '#9b8cff', painel: true },
  { id: 'joao',    n: 'João',    c: '#5b9cf5', painel: false },
  { id: 'sara',    n: 'Sara',    c: '#ef7aa8', painel: false },
];
const PANEL_USERS = ['euler', 'luis', 'richard'];
const AGENDA_USERS = ['joao', 'sara'];
const CARS = ['Dolphin Mini','Dolphin GS','Dolphin SE','Dolphin Plus','King','Yuan Pro','Yuan Plus','Song Pro','Song Plus','Song Premium',
  'Atto 2','Atto 8','Shark','Seal','Sealion','Geely EX2 Pro','Geely EX2 Max','Tiggo 7','Tiggo 8','Omoda 5','Omoda E5','Jaecoo 7'];
const HOUR = 3600000;
const SESSION_MS = 30 * 24 * HOUR;
const RESET_MS = 24 * HOUR;
const PANEL_ORIGIN = 'https://painel.upgradelab.com.br';

const json = (o, s) => new Response(JSON.stringify(o), { status: s || 200, headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' } });
const norm = s => String(s || '').normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase().trim();
const userId = s => { const u = norm(s); return u === 'luiz' ? 'luis' : u; };
const nameOf = id => (PEOPLE.find(p => p.id === id) || {}).n || id;
const maskEmail = e => { const [a, d] = String(e || '').split('@'); if (!d) return ''; return (a.length <= 2 ? a[0] + '*' : a[0] + '***' + a[a.length - 1]) + '@' + d; };
const hex = b => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, '0')).join('');
const rand = n => { const b = new Uint8Array(n); crypto.getRandomValues(b); return hex(b); };
async function pbkdf2(pass, salt) {
  const k = await crypto.subtle.importKey('raw', new TextEncoder().encode(pass), 'PBKDF2', false, ['deriveBits']);
  return hex(await crypto.subtle.deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: new TextEncoder().encode(salt), iterations: 100000 }, k, 256));
}
function b64png(b64) {
  const bin = atob(b64); const u = new Uint8Array(bin.length); for (let i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);
  return new Response(u, { headers: { 'content-type': 'image/png', 'cache-control': 'public, max-age=86400' } });
}

const MANIFEST = {
  name: 'Upgrade Lab Agenda', short_name: 'Agenda UL', id: '/', start_url: '/', scope: '/', display: 'standalone',
  background_color: '#0a0c10', theme_color: '#0a0c10', lang: 'pt-BR',
  icons: [
    { src: '/icon-192.png', sizes: '192x192', type: 'image/png', purpose: 'any' },
    { src: '/icon-512.png', sizes: '512x512', type: 'image/png', purpose: 'any' },
    { src: '/icon-512.png', sizes: '512x512', type: 'image/png', purpose: 'maskable' },
  ],
  // Android: WhatsApp → localização → Compartilhar → "Agenda UL" abre o formulário já com o local.
  share_target: { action: '/share', method: 'GET', params: { title: 'title', text: 'text', url: 'url' } },
};
// Service worker mínimo: deixa instalar como app e abre a última versão quando há rede.
const SW_JS = `self.addEventListener('install',e=>self.skipWaiting());
self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));
self.addEventListener('fetch',e=>{const u=new URL(e.request.url);if(e.request.method!=='GET'||u.pathname.startsWith('/api/')||u.pathname==='/ws')return;
e.respondWith(fetch(e.request).then(r=>{if(r.ok&&(u.pathname==='/'||u.pathname==='/share')){const c=r.clone();caches.open('agenda1').then(x=>x.put('/',c));}return r;}).catch(()=>caches.match('/').then(r=>r||new Response('Sem conexão',{status:503}))));});`;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const p = url.pathname;
    const GET = request.method === 'GET';
    if (GET && (p === '/' || p === '/index.html' || p === '/share'))
      return new Response(PAGE, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-cache' } });
    if (GET && p === '/manifest.webmanifest')
      return new Response(JSON.stringify(MANIFEST), { headers: { 'content-type': 'application/manifest+json; charset=utf-8', 'cache-control': 'no-cache' } });
    if (GET && p === '/sw.js') return new Response(SW_JS, { headers: { 'content-type': 'text/javascript; charset=utf-8', 'cache-control': 'no-cache' } });
    if (GET && (p === '/apple-touch-icon.png' || p === '/icon-180.png')) return b64png(ICON_180);
    if (GET && p === '/icon-192.png') return b64png(ICON_192);
    if (GET && (p === '/icon-512.png' || p === '/favicon.ico')) return b64png(ICON_512);
    if (p.startsWith('/api/') || p === '/ws') {
      const stub = env.AGENDA.get(env.AGENDA.idFromName('equipe'));
      return stub.fetch(request);
    }
    return new Response('Não encontrado', { status: 404 });
  },
};

export class AgendaHub {
  constructor(ctx, env) {
    this.ctx = ctx; this.env = env; this.sql = ctx.storage.sql;
    ctx.blockConcurrencyWhile(async () => {
      this.sql.exec(`CREATE TABLE IF NOT EXISTS accounts(user TEXT PRIMARY KEY, salt TEXT, hash TEXT, email TEXT, created INTEGER)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS sessions(token TEXT PRIMARY KEY, user TEXT, exp INTEGER)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS resets(user TEXT PRIMARY KEY, code TEXT, at INTEGER, tries INTEGER)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS fails(user TEXT PRIMARY KEY, n INTEGER, until INTEGER)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY AUTOINCREMENT, who TEXT, start INTEGER, dur INTEGER, k TEXT,
        cli TEXT, tel TEXT, car TEXT, descr TEXT, loc TEXT, by TEXT, updated INTEGER)`);
    });
  }
  rows(q, ...a) { return [...this.sql.exec(q, ...a)]; }
  one(q, ...a) { return this.rows(q, ...a)[0] || null; }

  // ---------- sessões ----------
  newSession(user) {
    const t = rand(24); const now = Date.now();
    this.sql.exec(`DELETE FROM sessions WHERE exp < ?`, now);
    this.sql.exec(`INSERT INTO sessions(token,user,exp) VALUES(?,?,?)`, t, user, now + SESSION_MS);
    return t;
  }
  sessionUser(t) {
    if (!t) return null;
    const r = this.one(`SELECT user,exp FROM sessions WHERE token=?`, t);
    return r && r.exp > Date.now() ? r.user : null;
  }
  tokenOf(req, url) {
    const h = req.headers.get('Authorization') || '';
    return h.startsWith('Bearer ') ? h.slice(7) : (url.searchParams.get('t') || '');
  }
  loginOk(user) { return json({ token: this.newSession(user), me: user }); }

  // ---------- painel (via service binding) ----------
  async panel(path, body) {
    const r = await this.env.PAINEL.fetch(new Request(PANEL_ORIGIN + path, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) }));
    const j = await r.json().catch(() => ({}));
    return { ok: r.ok && !j.error, status: r.status, j };
  }

  // ---------- e-mail (João/Sara) ----------
  async mail(to, subject, html) {
    const key = this.env.RESEND_API_KEY;
    if (!key) throw new Error('sem RESEND_API_KEY');
    const r = await fetch('https://api.resend.com/emails', { method: 'POST', headers: { Authorization: 'Bearer ' + key, 'content-type': 'application/json' },
      body: JSON.stringify({ from: this.env.MAIL_FROM || 'Upgrade Lab <nao-responda@upgradelab.com.br>', to: [to], subject, html }) });
    if (!r.ok) throw new Error('resend ' + r.status);
  }

  // ---------- horários ----------
  hour0() { return Math.floor(Date.now() / HOUR) * HOUR; }
  purge() { this.sql.exec(`DELETE FROM events WHERE start + dur*3600000 < ?`, this.hour0() - 2 * HOUR); }
  viewFor(user) {
    const h0 = this.hour0();
    return this.rows(`SELECT * FROM events WHERE start + dur*3600000 > ? AND start < ? ORDER BY start`, h0, h0 + 24 * HOUR).map(e => {
      const own = e.who === user;
      const loc = e.loc ? JSON.parse(e.loc) : null;
      return { id: e.id, who: e.who, start: e.start, dur: e.dur, k: e.k, cli: e.cli || '', tel: e.tel || '', car: e.car || '',
        desc: e.k === 'b' && !own ? '' : (e.descr || ''), loc, by: e.by, updated: e.updated };
    });
  }
  broadcast(change) {
    for (const ws of this.ctx.getWebSockets()) {
      const u = (ws.deserializeAttachment() || {}).user;
      try { ws.send(JSON.stringify({ t: 'snap', events: this.viewFor(u), change: change && change.who !== u ? change : null })); } catch (e) {}
    }
  }

  async parseLoc(raw) {
    const t = String(raw || '').trim().slice(0, 500);
    if (!t) return null;
    const coords = s => {
      let m = s.match(/!3d(-?\d{1,2}\.\d+)!4d(-?\d{1,3}\.\d+)/) || s.match(/@(-?\d{1,2}\.\d+),(-?\d{1,3}\.\d+)/)
        || s.match(/[?&](?:q|ll|query|destination|daddr)=(?:loc:)?(-?\d{1,2}\.\d+)(?:,|%2C)\s*(-?\d{1,3}\.\d+)/i)
        || s.match(/(-?\d{1,2}\.\d{3,})\s*,\s*(-?\d{1,3}\.\d{3,})/);
      if (!m) return null;
      const lat = +m[1], lng = +m[2];
      return Math.abs(lat) <= 90 && Math.abs(lng) <= 180 ? { lat, lng } : null;
    };
    const urlM = t.match(/https?:\/\/\S+/);
    let c = coords(decodeURIComponent(t));
    // link curto do Maps (maps.app.goo.gl / goo.gl/maps): segue os redirecionamentos e tira as coordenadas
    if (!c && urlM && /goo\.gl|maps\.google|google\.[a-z.]+\/maps/.test(urlM[0])) {
      try {
        let u = urlM[0];
        for (let i = 0; i < 4 && !c; i++) {
          const r = await fetch(u, { redirect: 'manual', headers: { 'user-agent': 'Mozilla/5.0' } });
          const nx = r.headers.get('location');
          if (!nx) { const body = (await r.text()).slice(0, 200000); c = coords(decodeURIComponent(body)); break; }
          u = new URL(nx, u).toString(); c = coords(decodeURIComponent(u));
        }
      } catch (e) {}
    }
    const label = t.replace(/https?:\/\/\S+/g, '').replace(/\s+/g, ' ').trim().replace(/[:\-–·,]+$/, '').trim().slice(0, 120);
    if (c) return { lat: c.lat, lng: c.lng, txt: label || 'Localização do WhatsApp', url: urlM ? urlM[0] : '' };
    if (urlM) return { txt: label || 'Link de localização', url: urlM[0] };
    return { txt: t.slice(0, 160) };
  }

  async saveEvent(user, b) {
    const h0 = this.hour0();
    const start = Math.floor(Number(b.start) / HOUR) * HOUR;
    let dur = Math.max(1, Math.min(4, parseInt(b.dur) || 1));
    if (!(start >= h0 && start < h0 + 24 * HOUR)) return json({ error: 'Esse horário já passou ou está fora das próximas 24 horas.' }, 400);
    dur = Math.min(dur, (h0 + 24 * HOUR - start) / HOUR);
    const k = ['p', 'r', 'b'].includes(b.k) ? b.k : 'p';
    const id = b.id ? parseInt(b.id) : 0;
    if (id) {
      const cur = this.one(`SELECT who FROM events WHERE id=?`, id);
      if (!cur) return json({ error: 'Esse horário não existe mais.' }, 404);
      if (cur.who !== user) return json({ error: 'Você só pode alterar a sua agenda.' }, 403);
    }
    const s = v => String(v || '').trim();
    const cli = k === 'b' ? '' : s(b.cli).slice(0, 80);
    if (k !== 'b' && !cli) return json({ error: 'Coloque o nome do cliente.' }, 400);
    const car = k === 'b' ? '' : (CARS.includes(b.car) ? b.car : '');
    const tel = k === 'b' ? '' : s(b.tel).replace(/[^\d+() -]/g, '').slice(0, 25);
    const descr = s(b.desc).slice(0, 500);
    const loc = k === 'p' ? await this.parseLoc(b.loc) : null;
    const clash = this.one(`SELECT id,k,cli FROM events WHERE who=? AND id<>? AND start < ? AND start + dur*3600000 > ?`, user, id, start + dur * HOUR, start);
    if (clash) return json({ error: 'Você já tem ' + (clash.k === 'b' ? 'um compromisso particular' : clash.cli) + ' nesse horário.' }, 409);
    const now = Date.now();
    if (id) this.sql.exec(`UPDATE events SET start=?,dur=?,k=?,cli=?,tel=?,car=?,descr=?,loc=?,by=?,updated=? WHERE id=?`,
      start, dur, k, cli, tel, car, descr, loc ? JSON.stringify(loc) : null, user, now, id);
    else this.sql.exec(`INSERT INTO events(who,start,dur,k,cli,tel,car,descr,loc,by,updated) VALUES(?,?,?,?,?,?,?,?,?,?,?)`,
      user, start, dur, k, cli, tel, car, descr, loc ? JSON.stringify(loc) : null, user, now);
    this.purge();
    this.broadcast({ who: user, act: id ? 'edit' : 'new', start, dur, k, car });
    return json({ ok: true, events: this.viewFor(user) });
  }

  async fetch(request) {
    const url = new URL(request.url);
    const p = url.pathname;
    const POST = request.method === 'POST';
    const body = POST ? await request.json().catch(() => ({})) : {};

    // ----- login -----
    if (POST && p === '/api/login') {
      const user = userId(body.user), pass = String(body.pass || '');
      if (PANEL_USERS.includes(user)) {
        if (!pass) return json({ error: 'Usuário ou senha inválidos.' }, 401);
        const r = await this.panel('/api/login', { user, pass });
        return r.ok && r.j.token ? this.loginOk(user) : json({ error: 'Usuário ou senha inválidos.' }, 401);
      }
      if (AGENDA_USERS.includes(user)) {
        const acc = this.one(`SELECT * FROM accounts WHERE user=?`, user);
        if (!acc) return json({ first: true, user, name: nameOf(user) });
        const f = this.one(`SELECT n,until FROM fails WHERE user=?`, user);
        if (f && f.until > Date.now()) return json({ error: 'Muitas tentativas. Espere 10 minutos ou use "Esqueci minha senha".' }, 429);
        if (pass && acc.hash === await pbkdf2(pass, acc.salt)) { this.sql.exec(`DELETE FROM fails WHERE user=?`, user); return this.loginOk(user); }
        const n = (f ? f.n : 0) + 1;
        this.sql.exec(`INSERT OR REPLACE INTO fails(user,n,until) VALUES(?,?,?)`, user, n >= 5 ? 0 : n, n >= 5 ? Date.now() + 10 * 60000 : 0);
        return json({ error: 'Usuário ou senha inválidos.' }, 401);
      }
      return json({ error: 'Usuário ou senha inválidos.' }, 401);
    }
    // ----- primeiro acesso (João/Sara) -----
    if (POST && p === '/api/first') {
      const user = userId(body.user), pass = String(body.pass || ''), email = String(body.email || '').trim().toLowerCase();
      if (!AGENDA_USERS.includes(user)) return json({ error: 'Usuário inválido.' }, 400);
      if (this.one(`SELECT user FROM accounts WHERE user=?`, user)) return json({ error: 'Essa conta já foi criada. Entre com a senha.' }, 409);
      if (pass.length < 8) return json({ error: 'A senha precisa ter pelo menos 8 caracteres.' }, 400);
      if (!/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email)) return json({ error: 'Digite um e-mail válido.' }, 400);
      const salt = rand(16);
      this.sql.exec(`INSERT INTO accounts(user,salt,hash,email,created) VALUES(?,?,?,?,?)`, user, salt, await pbkdf2(pass, salt), email, Date.now());
      return this.loginOk(user);
    }
    // ----- esqueci a senha -----
    if (POST && p === '/api/forgot-request') {
      const user = userId(body.user);
      if (PANEL_USERS.includes(user)) {
        const r = await this.panel('/api/forgot-request', { user });
        return r.ok ? json({ ok: true, hint: r.j.hint || '' }) : json({ error: r.j.error || 'Não consegui enviar agora. Tente de novo.' }, 502);
      }
      if (AGENDA_USERS.includes(user)) {
        const acc = this.one(`SELECT email FROM accounts WHERE user=?`, user);
        if (!acc) return json({ error: nameOf(user) + ' ainda não tem conta. Volte e entre com o usuário para fazer o primeiro acesso.' }, 400);
        const prev = this.one(`SELECT at FROM resets WHERE user=?`, user);
        if (!prev || Date.now() - prev.at > 10 * 60000) {
          const code = String(100000 + (crypto.getRandomValues(new Uint32Array(1))[0] % 900000));
          this.sql.exec(`INSERT OR REPLACE INTO resets(user,code,at,tries) VALUES(?,?,?,0)`, user, code, Date.now());
          const html = '<div style="font-family:system-ui,Arial,sans-serif;font-size:15px;color:#0d1b17;line-height:1.5"><p>Olá, ' + nameOf(user) + '.</p>'
            + '<p>Seu código para criar uma senha nova na Agenda da Upgrade Lab é:</p>'
            + '<p style="font-size:30px;font-weight:700;letter-spacing:5px;margin:16px 0;color:#0b7a5f">' + code + '</p>'
            + '<p>Ele vale por 24 horas e só pode ser usado uma vez. Se você não pediu isso, ignore este e-mail.</p></div>';
          try { await this.mail(acc.email, 'Código para redefinir sua senha — Agenda Upgrade Lab', html); }
          catch (e) { this.sql.exec(`DELETE FROM resets WHERE user=?`, user); return json({ error: 'Não consegui enviar o e-mail agora. Avise o Euler.' }, 502); }
        }
        return json({ ok: true, hint: maskEmail(acc.email) });
      }
      return json({ ok: true, hint: '' });
    }
    if (POST && p === '/api/forgot-reset') {
      const user = userId(body.user), code = String(body.code || '').replace(/\D/g, ''), pass = String(body.pass || '');
      if (pass.length < 8) return json({ error: 'A senha nova precisa ter pelo menos 8 caracteres.' }, 400);
      if (PANEL_USERS.includes(user)) {
        const v = await this.panel('/api/forgot-verify', { user, code });
        if (!v.ok || !v.j.rt) return json({ error: v.j.error || 'Código inválido.' }, 400);
        const s = await this.panel('/api/forgot-set', { rt: v.j.rt, pass });
        return s.ok ? json({ ok: true }) : json({ error: s.j.error || 'Não consegui salvar.' }, 400);
      }
      const r = AGENDA_USERS.includes(user) ? this.one(`SELECT * FROM resets WHERE user=?`, user) : null;
      if (!r || Date.now() - r.at > RESET_MS) return json({ error: 'Código inválido ou expirado. Peça um novo.' }, 400);
      if (r.code !== code) {
        const t = r.tries + 1;
        if (t >= 5) { this.sql.exec(`DELETE FROM resets WHERE user=?`, user); return json({ error: 'Código errado muitas vezes. Peça um novo.' }, 400); }
        this.sql.exec(`UPDATE resets SET tries=? WHERE user=?`, t, user);
        return json({ error: 'Código incorreto. Restam ' + (5 - t) + ' tentativas.' }, 400);
      }
      const salt = rand(16);
      this.sql.exec(`UPDATE accounts SET salt=?, hash=? WHERE user=?`, salt, await pbkdf2(pass, salt), user);
      this.sql.exec(`DELETE FROM resets WHERE user=?`, user);
      this.sql.exec(`DELETE FROM sessions WHERE user=?`, user);
      this.sql.exec(`DELETE FROM fails WHERE user=?`, user);
      return json({ ok: true });
    }

    // ----- daqui pra baixo, precisa estar logado -----
    const user = this.sessionUser(this.tokenOf(request, url));
    if (!user) return json({ error: 'login' }, 401);

    if (p === '/ws') {
      if (request.headers.get('Upgrade') !== 'websocket') return new Response('esperado websocket', { status: 426 });
      const pair = new WebSocketPair();
      this.ctx.acceptWebSocket(pair[1]);
      pair[1].serializeAttachment({ user });
      pair[1].send(JSON.stringify({ t: 'snap', events: this.viewFor(user) }));
      return new Response(null, { status: 101, webSocket: pair[0] });
    }
    if (request.method === 'GET' && p === '/api/me') {
      const acc = this.one(`SELECT email FROM accounts WHERE user=?`, user);
      return json({ me: user, people: PEOPLE, cars: CARS, email: acc ? maskEmail(acc.email) : '', events: this.viewFor(user), now: Date.now() });
    }
    if (POST && p === '/api/logout') { this.sql.exec(`DELETE FROM sessions WHERE token=?`, this.tokenOf(request, url)); return json({ ok: true }); }
    if (POST && p === '/api/events') return await this.saveEvent(user, body);
    if (POST && p === '/api/events/delete') {
      const id = parseInt(body.id);
      const cur = this.one(`SELECT who,start,dur,k,car FROM events WHERE id=?`, id);
      if (!cur) return json({ ok: true, events: this.viewFor(user) });
      if (cur.who !== user) return json({ error: 'Você só pode alterar a sua agenda.' }, 403);
      this.sql.exec(`DELETE FROM events WHERE id=?`, id);
      this.broadcast({ who: user, act: 'del', start: cur.start, dur: cur.dur, k: cur.k, car: cur.car });
      return json({ ok: true, events: this.viewFor(user) });
    }
    return json({ error: 'não encontrado' }, 404);
  }

  async webSocketMessage(ws, msg) { if (msg === 'ping') { try { ws.send('pong'); } catch (e) {} } }
  async webSocketClose(ws, code) { try { ws.close(code, 'tchau'); } catch (e) {} }
  async webSocketError(ws) { try { ws.close(1011, 'erro'); } catch (e) {} }
}
