// ============================================================================
//  Câmeras ao vivo — hub de sinalização (1 Durable Object por carro)
//
//  O vídeo NÃO passa por aqui: carro e celular trocam só as "propostas" WebRTC (SDP) por
//  este hub e depois o vídeo vai direto (ou pelo TURN da Cloudflare, quando a operadora bloqueia).
//
//  Conexões (WebSocket, com hibernação — parado não custa tempo de execução):
//    carro   → /ws/car?id=<carId>                 tag 'car'
//    celular → /c/ws?car=<carId>&t=<token>        tags 'viewer', 'v:<viewerId>'
//
//  Mensagens (JSON):
//    hub→celular  {t:'hello', online, ice}   {t:'online'}  {t:'offline'}
//    celular→hub  {t:'start'}  {t:'answer', sdp}  {t:'stop'}
//    hub→carro    {t:'start', v, ice}  {t:'answer', v, sdp}  {t:'stop', v}
//    carro→hub    {t:'offer', v, sdp}  {t:'info', v, ...}  {t:'error', v, msg}  → repassado ao celular v
//  "ping" (texto) é respondido com "pong" pelo próprio runtime, sem acordar o objeto.
// ============================================================================

const MAX_VIEWERS = 3;
let iceCache = null;  // {at, servers} — por isolate
export let iceErr = '';  // motivo da última falha ao gerar o TURN (aparece na página de teste)

/** STUN sempre; TURN da Cloudflare quando os segredos TURN_KEY_ID / TURN_KEY_TOKEN existem no Worker. */
export async function iceServers(env){
  const stun = [{urls: ['stun:stun.cloudflare.com:3478']}];
  if(!env.TURN_KEY_ID || !env.TURN_KEY_TOKEN){ iceErr = 'segredos TURN_KEY_ID/TURN_KEY_TOKEN não encontrados no Worker'; return stun; }
  if(iceCache && Date.now() - iceCache.at < 30 * 60 * 1000) return iceCache.servers;
  try{
    const r = await fetch('https://rtc.live.cloudflare.com/v1/turn/keys/' + String(env.TURN_KEY_ID).trim() + '/credentials/generate-ice-servers', {
      method: 'POST',
      headers: {'Authorization': 'Bearer ' + String(env.TURN_KEY_TOKEN).trim(), 'Content-Type': 'application/json'},
      body: JSON.stringify({ttl: 7200})
    });
    if(!r.ok){ iceErr = 'Cloudflare recusou a chave TURN (HTTP ' + r.status + '): ' + (await r.text().catch(() => '')).slice(0, 160); return stun; }
    const j = await r.json();
    let list = Array.isArray(j.iceServers) ? j.iceServers : (j.iceServers ? [j.iceServers] : []);
    // Sem trickle ICE, as URLs na porta 53 só atrasam (recomendação da própria Cloudflare).
    list = list.map(s => {
      const urls = (Array.isArray(s.urls) ? s.urls : [s.urls]).filter(u => u && !/:53(\?|$)/.test(u));
      return Object.assign({}, s, {urls});
    }).filter(s => s.urls.length);
    if(!list.length){ iceErr = 'Cloudflare respondeu sem servidores: ' + JSON.stringify(j).slice(0, 160); return stun; }
    iceErr = '';
    const servers = list;
    iceCache = {at: Date.now(), servers};
    return servers;
  }catch(e){ iceErr = 'erro ao falar com a Cloudflare: ' + String(e && e.message || e).slice(0, 120); return stun; }
}

function send(ws, obj){ try{ ws.send(JSON.stringify(obj)); }catch(e){} }

import { notifyCar } from './push.js';

export class CarHub {
  constructor(ctx, env){
    this.ctx = ctx; this.env = env;
    try{ ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('ping', 'pong')); }catch(e){}
  }

  // ---- telemetria da bateria (SQLite do próprio objeto: 1 linha a cada ~2 min, guarda 30 dias) ----
  sql(){ if(!this._sqlOk){ this.ctx.storage.sql.exec('CREATE TABLE IF NOT EXISTS tele(ts INTEGER PRIMARY KEY, soc REAL, v12 REAL, lvl INTEGER, sys INTEGER)'); this._sqlOk = true; } return this.ctx.storage.sql; }
  async saveTele(m){
    const num = (x) => (typeof x === 'number' && isFinite(x)) ? x : null;
    const soc = num(m.soc), v12 = num(m.v12);
    let now = Date.now();
    // O carro pode mandar o horário da leitura (ex.: leituras guardadas enquanto estava sem internet).
    if(typeof m.ts === 'number' && m.ts > now - 31 * 86400000 && m.ts <= now + 60000) now = Math.round(m.ts);
    // Snapshot MESCLADO: posição vem a cada ~20 s sozinha (para o mapa em tempo real) e não pode apagar
    // odômetro/saúde/autonomia. Junta os campos novos no que já havia. Se o DO hibernou, a memória
    // zerou: recarrega do armazenamento ANTES de mesclar, senão uma posição sozinha apagaria o resto.
    try{
      if(!this._batx) this._batx = (await this.ctx.storage.get('batx')) || {};
      const snap = Object.assign({}, this._batx);
      ['soc','v12','v12lvl','soh','odo','range','btemp','kwh','lat','lng','spd','gpsAcc','gas','grange','kmh','otemp','chg','mov','acc','teto'].forEach(function(k){ const x = num(m[k]); if(x != null) snap[k] = x; });
      // v228: leitura com bateria e SEM combustível = carro sem tanque (ou valor falso descartado) → apaga a
      // gasolina antiga do resumo (o Geely EX2 elétrico mostrava ícone de gasolina por um valor velho).
      // v236: vidros do Chery/Jetour (só leitura): [motorista, passageiro, tras. esq., tras. dir.], 1 = aberto
      if(Array.isArray(m.vidros) && m.vidros.length === 4) snap.vidros = m.vidros.map(function(x){ return x ? 1 : 0; });
      // v241: calibragem dos pneus (psi) [dian. esq., dian. dir., tras. esq., tras. dir.] e porta-malas elétrico
      if(Array.isArray(m.pneus) && m.pneus.length === 4) snap.pneus = m.pneus.map(function(x){ const v = num(x); return (v != null && v > 5 && v < 80) ? Math.round(v) : null; });
      if(m.pm === 1) snap.pm = 1; else if(num(m.soc) != null) delete snap.pm;   // leitura completa sem pm = carro sem porta-malas elétrico
      if(num(m.soc) != null && num(m.gas) == null){ delete snap.gas; delete snap.grange; }
      snap.ts = now;
      // Acumuladores de VIDA (bateria usada / tempo dirigindo) p/ Trip A/B — contados NO CARRO (mesmo
      // offline) e reportados aqui; o painel guarda a base no "zerar" e mostra o delta. Só guarda.
      { const sl = num(m.socUsedLife); if(sl != null) snap.socUsedLife = sl; }
      { const dl = num(m.driveMsLife); if(dl != null) snap.driveMsLife = dl; }
      this._batx = snap;
      this.ctx.storage.put('batx', snap);
    }catch(e){}
    // Autonomia estimada (consumo real dos últimos 50 km): guarda 1 ponto a cada ~0,5 km rodado.
    try{ this.saveCons(num(m.odo), soc, num(m.kwh), now); }catch(e){}
    // Histórico (gráfico) e alertas só quando há leitura de bateria; posição sozinha não entra aqui.
    if(soc == null && v12 == null) return;
    this.sql().exec('INSERT OR REPLACE INTO tele(ts, soc, v12, lvl, sys) VALUES (?, ?, ?, ?, ?)', now, soc, v12, num(m.v12lvl), num(m.sys));
    if(typeof m.vig === 'string') this.ctx.storage.put('vig', {s: m.vig.slice(0, 20), ts: now});
    this.ctx.waitUntil(this.alerts(v12, typeof m.vig === 'string' ? m.vig : '', soc).catch(() => {}));
    if(Math.random() < 0.02) this.sql().exec('DELETE FROM tele WHERE ts < ?', now - 30 * 86400000);
  }
  // Notificações no celular do cliente: 12V baixa (≤ 12,7 V) e modo guardião desligado por segurança.
  async alerts(v12, vig, soc){
    const st = (await this.ctx.storage.get('alert')) || {warn: false, cut: false};
    let msg = null;
    const fmt = (x, d) => Number(x).toLocaleString('pt-BR', {minimumFractionDigits: d, maximumFractionDigits: d});
    if(v12 != null){
      if(v12 <= 12.7 && !st.warn){ st.warn = true; msg = ['🔋 Bateria 12V baixa', 'A bateria 12V está em ' + fmt(v12, 1) + ' V. Se ficar abaixo de 12,6 V por 10 minutos, o modo guardião desliga sozinho para proteger o carro.', 'v12']; }
      else if(v12 >= 12.9 && st.warn) st.warn = false;
    }
    if(vig.indexOf('cut_') === 0 && !st.cut){
      st.cut = true;
      msg = vig === 'cut_soc'
        ? ['🛡 Modo guardião desligado', 'Por segurança, o modo guardião foi desligado: a bateria de tração está abaixo de 5%' + (soc != null ? ' (' + fmt(soc, 1) + '%)' : '') + '. As câmeras voltam quando o carro for carregado.', 'cut']
        : ['🛡 Modo guardião desligado', 'Por segurança, o modo guardião foi desligado: a bateria 12V ficou abaixo de 12,6 V' + (v12 != null ? ' (' + fmt(v12, 1) + ' V)' : '') + '. Ela é a bateria que liga o carro. As câmeras voltam quando o carro for ligado.', 'cut'];
    } else if(vig === 'on' && st.cut) st.cut = false;
    await this.ctx.storage.put('alert', st);
    if(!msg) return;
    const id = await this.ctx.storage.get('carId'); if(!id) return;
    const car = await this.env.KV.get('car:' + id, {type: 'json'});
    await notifyCar(this.env, id, msg[0] + (car && car.nome ? ' — ' + car.nome : ''), msg[1], msg[2]);
  }

  // ---- AUTONOMIA ESTIMADA pelo consumo real do carro (últimos 50 km) ----
  consSql(){ if(!this._consOk){ this.ctx.storage.sql.exec('CREATE TABLE IF NOT EXISTS cons(odo REAL PRIMARY KEY, ts INTEGER, soc REAL, kwh REAL)'); this._consOk = true; } return this.ctx.storage.sql; }
  saveCons(odo, soc, kwh, ts){
    if(odo == null || soc == null || odo <= 0) return;
    const db = this.consSql();
    const last = db.exec('SELECT odo FROM cons ORDER BY odo DESC LIMIT 1').toArray()[0];
    if(last && odo < last.odo + 0.5) return;          // só quando andou (≥ 0,5 km desde o último ponto)
    db.exec('INSERT OR REPLACE INTO cons(odo, ts, soc, kwh) VALUES (?, ?, ?, ?)', odo, ts, soc, kwh);
    if(Math.random() < 0.05) db.exec('DELETE FROM cons WHERE odo < ?', odo - 400);
  }
  /**
   * Km por 1% de bateria nos últimos 50 km RODADOS (só trechos andando; recarga parado não entra).
   * Antes de juntar 50 km, mistura com a autonomia do próprio carro na proporção do que já rodou.
   */
  autonomia(bat){
    try{
      if(!bat || bat.soc == null) return null;
      const rows = this.consSql().exec('SELECT odo, soc, kwh FROM cons ORDER BY odo DESC LIMIT 400').toArray();
      if(rows.length < 2) return null;
      let km = 0, pct = 0, kwh = 0, kwhOk = true;
      for(let i = 0; i < rows.length - 1 && km < 50; i++){
        const a = rows[i], b = rows[i + 1];                 // a = mais novo
        const dOdo = a.odo - b.odo, dSoc = b.soc - a.soc;
        if(dOdo <= 0 || dOdo > 30) continue;                // buraco grande (sem dados): ignora
        if(dSoc < -2) continue;                             // subiu > 2%: recarregou nesse intervalo
        km += dOdo; pct += dSoc;
        if(a.kwh != null && b.kwh != null && a.kwh >= b.kwh) kwh += (a.kwh - b.kwh); else kwhOk = false;
      }
      if(km < 3 || pct <= 0.3) return null;
      const kmPorPct = km / pct;
      const propria = Math.round(bat.soc * kmPorPct);
      const peso = Math.min(1, km / 50);
      const carro = (typeof bat.range === 'number' && bat.range > 0) ? bat.range : null;
      const est = carro != null ? Math.round(propria * peso + carro * (1 - peso)) : propria;
      return { km: est, base: Math.round(km), cons: (kwhOk && kwh > 0) ? Math.round(kwh / km * 1000) / 10 : null, carro: carro, cheio: Math.round(100 * kmPorPct) };
    }catch(e){ return null; }
  }

  lastTele(){ try{ const r = this.sql().exec('SELECT ts, soc, v12 FROM tele ORDER BY ts DESC LIMIT 1').toArray(); return r[0] || null; }catch(e){ return null; } }

  cars(except){ return this.ctx.getWebSockets('car').filter(w => w !== except); }
  // O carro mais recente e ABERTO: depois de trocar de rede, a conexão antiga pode demorar a sumir da lista.
  car(){
    let best = null, bestAt = -1;
    for(const w of this.cars()){
      if(w.readyState !== 1) continue;
      const a = w.deserializeAttachment() || {};
      if(a.replaced) continue;
      if((a.at || 0) > bestAt){ best = w; bestAt = a.at || 0; }
    }
    return best;
  }
  viewers(except){ return this.ctx.getWebSockets('viewer').filter(w => w !== except); }

  async fetch(request){
    const url = new URL(request.url);
    if(url.pathname === '/status'){
      // bat = snapshot completo (odômetro/saúde/autonomia/temp/posição) sobreposto pela última leitura
      // de soc/v12 do histórico (mais fresca). Assim o painel mostra tudo, não só bateria e 12V.
      const bx = this._batx || (await this.ctx.storage.get('batx')) || null;
      const lt = this.lastTele();
      const bat = (bx || lt) ? Object.assign({}, bx || {}, lt || {}) : null;
      if(bat){ const e = this.autonomia(bat); if(e) bat.est = e; }
      return Response.json({online: !!this.car(), viewers: this.viewers().length, bat: bat, vig: (await this.ctx.storage.get('vig')) || null, ac: (await this.ctx.storage.get('ac')) || null});
    }
    if(url.pathname === '/tele'){
      const h = Math.min(24 * 30, Math.max(1, Number(url.searchParams.get('h')) || 24));
      let rows = [];
      try{ rows = this.sql().exec('SELECT ts, soc, v12 FROM tele WHERE ts >= ? ORDER BY ts', Date.now() - h * 3600000).toArray(); }catch(e){}
      // Muitos pontos (7 dias): fica com no máximo ~800, sem perder o começo e o fim.
      if(rows.length > 800){ const step = rows.length / 800, out = []; for(let i = 0; i < 800; i++) out.push(rows[Math.floor(i * step)]); out.push(rows[rows.length - 1]); rows = out; }
      return Response.json({last: this.lastTele(), rows, vig: (await this.ctx.storage.get('vig')) || null});
    }
    if(url.pathname === '/recstream') return this.recStream(request, url);
    if(url.pathname === '/push') return this.recPush(request, url);
    if(request.headers.get('Upgrade') !== 'websocket') return new Response('esperava websocket', {status: 426});

    const role = request.headers.get('X-Role');
    const pair = new WebSocketPair();
    const client = pair[0], server = pair[1];

    if(role === 'car'){
      // Só uma conexão de carro por vez: a nova substitui a antiga (ex.: reconexão após queda de rede).
      for(const old of this.cars()){ try{ old.serializeAttachment({replaced: true}); old.close(4000, 'replaced'); }catch(e){} }
      this.ctx.acceptWebSocket(server, ['car']);
      server.serializeAttachment({role: 'car', at: Date.now()});
      try{ const cid = new URL(request.url).searchParams.get('id'); if(cid) this.ctx.storage.put('carId', cid); }catch(e){}
      for(const v of this.viewers()) send(v, {t: 'online'});
    } else if(role === 'viewer'){
      if(this.viewers().length >= MAX_VIEWERS) return new Response('muitos celulares assistindo', {status: 429});
      const vid = (request.headers.get('X-Viewer') || 'anon').slice(0, 120);
      this.ctx.acceptWebSocket(server, ['viewer', 'v:' + vid]);
      server.serializeAttachment({role: 'viewer', vid, cam: request.headers.get('X-Cam') !== '0', ctl: request.headers.get('X-Ctl') === '1',
        remote: request.headers.get('X-Remote') === '1', admin: (request.headers.get('X-Admin') || '').slice(0, 40)});
      const ice = await iceServers(this.env);
      send(server, {t: 'hello', online: !!this.car(), ice, iceErr});
    } else {
      return new Response('role', {status: 400});
    }
    return new Response(null, {status: 101, webSocket: client});
  }

  /** v245: entrega um clipe da memória do carro por HTTP, com Range — o navegador toca enquanto chega e pode
   *  avançar/voltar; com dl=1 vira download normal (em segundo plano no celular).
   *  O VÍDEO NÃO PASSA PELO WEBSOCKET (na v244 passava e entupia câmera/telemetria/comandos): pelo websocket vai
   *  só um pedido curto (recpush); o carro abre um POST HTTP separado (/hub/push/<carro>/<rid>) com os bytes, que
   *  é ligado direto na resposta do celular. Se o celular cancelar, o POST do carro cai junto.
   *  Carro sem suporte (v244 ou antes): 501 → o painel usa o jeito antigo. */
  async recStream(request, url){
    const car = this.car();
    if(!car) return new Response('O carro está offline.', {status: 503});
    const f = String(url.searchParams.get('f') || '').slice(0, 80);
    const carId = String(url.searchParams.get('car') || '');
    const dl = url.searchParams.get('dl') === '1';
    if(!this._parts) this._parts = new Map();
    if(!this._push) this._push = new Map();
    const rid6 = () => { const r = new Uint8Array(12); crypto.getRandomValues(r); return [...r].map(x => x.toString(16).padStart(2, '0')).join(''); };
    // 1) pergunta o tamanho (resposta de 1 byte pelo websocket — não pesa)
    const info = await new Promise((res) => {
      const rid = rid6();
      const tm = setTimeout(() => { this._parts.delete(rid); res(null); }, 12000);
      this._parts.set(rid, {res: (m) => { clearTimeout(tm); res(m); }});
      send(car, {t: 'recrange', v: 'http', f, rid, off: 0, len: 1});
    });
    if(!info) return new Response('O carro não respondeu.', {status: 504});
    if(info.err) return new Response(String(info.err), {status: 404});
    if(!info.push) return new Response('carro sem suporte (atualizar o app)', {status: 501});
    const size = Number(info.size) || 0;
    const rg = /bytes=(\d+)-(\d*)/.exec(request.headers.get('Range') || '');
    const start = rg ? Number(rg[1]) : 0;
    if(start >= size) return new Response(null, {status: 416, headers: {'Content-Range': 'bytes */' + size}});
    let end = size - 1;
    if(rg && rg[2]) end = Math.min(Number(rg[2]), size - 1);
    const len = end - start + 1;
    const h = {'Content-Type': 'video/mp4', 'Accept-Ranges': 'bytes', 'Cache-Control': 'private, max-age=3600', 'Content-Length': String(len)};
    if(dl) h['Content-Disposition'] = 'attachment; filename="' + String(info.name || 'gravacao.mp4').replace(/[^\w.-]/g, '_') + '"';
    if(rg) h['Content-Range'] = 'bytes ' + start + '-' + end + '/' + size;
    const st = rg ? 206 : 200;
    if(request.method === 'HEAD') return new Response(null, {status: st, headers: h});
    // pedidos minúsculos (o teste do painel pede 2 bytes): responde já, pelo websocket
    if(len <= 1024){
      const m = await new Promise((res) => {
        const rid = rid6();
        const tm = setTimeout(() => { this._parts.delete(rid); res(null); }, 12000);
        this._parts.set(rid, {res: (x) => { clearTimeout(tm); res(x); }});
        send(car, {t: 'recrange', v: 'http', f, rid, off: start, len: len});
      });
      if(!m || m.err) return new Response('O carro não respondeu.', {status: 504});
      const sb = atob(m.d || ''); const u = new Uint8Array(sb.length); for(let i = 0; i < sb.length; i++) u[i] = sb.charCodeAt(i);
      return new Response(u.subarray(0, len), {status: st, headers: h});
    }
    const fs = new FixedLengthStream(len);
    const SEG = 32 * 1024 * 1024;   // cada POST do carro leva no máximo 32 MB (limite de corpo do Worker)
    (async () => {
      try{
        for(let off = start; off <= end; off += SEG){
          const n = Math.min(SEG, end - off + 1);
          const rid = rid6();
          const chegou = new Promise((res, rej) => {
            const tm = setTimeout(() => { this._push.delete(rid); rej(new Error('o carro não enviou')); }, 30000);
            this._push.set(rid, {n, res: (x) => { clearTimeout(tm); res(x); }});
          });
          const c = this.car(); if(!c) throw new Error('offline');
          send(c, {t: 'recpush', v: 'http', f, rid, off, len: n, url: '/hub/push/' + encodeURIComponent(carId) + '/' + rid});
          const p = await chegou;                      // {body, fim(ok)}
          try{ await p.body.pipeTo(fs.writable, {preventClose: true}); p.fim(true); }
          catch(e){ p.fim(false); throw e; }
        }
        await fs.writable.close();
      }catch(e){ try{ await fs.writable.abort(e); }catch(x){} }
    })();
    return new Response(fs.readable, {status: st, headers: h});
  }

  /** v245: o POST do carro com os bytes do clipe (ver recStream). */
  async recPush(request, url){
    const rid = String(url.searchParams.get('rid') || '');
    const e = this._push && this._push.get(rid);
    if(!e || request.method !== 'POST' || !request.body) return new Response('pedido desconhecido', {status: 404});
    this._push.delete(rid);
    let fimRes; const fim = new Promise(r => { fimRes = r; });
    e.res({body: request.body, fim: (ok) => fimRes(ok)});
    const ok = await fim;
    return new Response(ok ? 'ok' : 'cancelado', {status: ok ? 200 : 499});
  }

  async webSocketMessage(ws, msg){
    if(typeof msg !== 'string') return;
    let m; try{ m = JSON.parse(msg); }catch(e){ return; }
    const a = ws.deserializeAttachment() || {};

    if(a.role === 'car'){
      if(m && m.t === 'tele'){ try{ await this.saveTele(m); }catch(e){} return; }
      // v234: sentinela viu movimento com o carro desligado → avisa o celular do cliente (no máximo 1 a cada 3 min)
      if(m && m.t === 'sentinela'){
        try{
          const last = (await this.ctx.storage.get('sentAt')) || 0;
          if(Date.now() - last > 180000){
            await this.ctx.storage.put('sentAt', Date.now());
            const id = await this.ctx.storage.get('carId');
            if(id){ const car = await this.env.KV.get('car:' + id, {type: 'json'});
              await notifyCar(this.env, id, '🛡 Sentinela' + (car && car.nome ? ' — ' + car.nome : ''), 'Movimento perto do carro' + (m.hora ? ' às ' + String(m.hora).slice(0, 5) : '') + '. O clipe está em Gravações › Sentinela.', 'sent'); }
          }
        }catch(e){}
        return;
      }
      if(m && m.t === 'ac'){ try{ this.ctx.storage.put('ac', {on: m.on, temp: m.temp, fan: m.fan, ts: Date.now()}); }catch(e){} for(const v of this.viewers()) send(v, m); return; }
      // v244: pedaço de clipe pedido pelo streaming HTTP (recStream)
      if(m && m.t === 'recpart' && m.rid && this._parts && this._parts.has(m.rid)){ const pp = this._parts.get(m.rid); this._parts.delete(m.rid); pp.res(m); return; }
      // carro → celular específico
      if(!m || !m.v) return;
      for(const v of this.ctx.getWebSockets('v:' + m.v)) send(v, m);
      return;
    }
    if(a.role === 'viewer'){
      const car = this.car();
      if(m.t === 'ctl'){
        const cmd = String(m.cmd || ''), n = Math.round(Number(m.n));
        // Gravação das câmeras (rec_*): liberada com permissão de CÂMERA; o resto exige Controles.
        const isRec = cmd.indexOf('rec_') === 0 || cmd.indexOf('sent_') === 0;   // v234: sentinela também é câmera
        if(!a.ctl && !(isRec && a.cam)) return send(ws, {t: 'ctlres', ok: false, msg: isRec ? 'Câmeras não liberadas para este carro' : 'Controles não liberados para este carro'});
        if(!car) return send(ws, {t: 'offline'});
        const ok = {lock:1, unlock:1, flash:1, find:1, ac_on:1, ac_off:1, car_on:1, car_off:1, mic_reset:1, reboot_unit:1,
                    review_on:1, review_off:1, wallpaper:1, wallpaper_reset:1, perms_repair:1, loc_fix:1,
                    stats:1, rec_on:1, rec_off:1, rec_get:1, sent_on:1, sent_off:1,
                    win_open:1, win_close:1, win_stop:1, win_vent:1, trunk_open:1, trunk_close:1, trunk_stop:1, roof_open:1, roof_close:1, shade_open:1, shade_close:1}[cmd] || (cmd === 'temp' && n >= 17 && n <= 33) || (cmd === 'fan' && n >= 1 && n <= 7) || (cmd === 'win' && n >= 1 && n <= 3) || (cmd === 'rec_q' && n >= 0 && n <= 2) || (cmd === 'rec_gb' && n >= 1 && n <= 512) || (cmd === 'sent_sens' && n >= 0 && n <= 2) || (cmd === 'rec_audio' && (n === 0 || n === 1)) || (cmd === 'rec_seg' && n >= 1 && n <= 10);
        if(!ok) return send(ws, {t: 'ctlres', ok: false, msg: 'comando inválido'});
        return send(car, {t: 'ctl', v: a.vid, cmd, n: (cmd === 'temp' || cmd === 'fan' || cmd === 'win' || cmd === 'rec_q' || cmd === 'rec_gb' || cmd === 'sent_sens' || cmd === 'rec_audio' || cmd === 'rec_seg') ? n : 0});
      }
      // Gravações (v190): listar/baixar clipes — liberado com permissão de CÂMERA. As respostas do carro
      // (reclist/recmeta/recchunk) voltam pelo repasse genérico carro→viewer.
      if(m.t === 'rec_list' || m.t === 'recfetch' || m.t === 'recack' || m.t === 'recstop' || m.t === 'recthumb'){
        if(!a.cam) return send(ws, {t: 'error', msg: 'Câmeras não liberadas para este carro'});
        if(!car) return send(ws, {t: 'offline'});
        const out = {t: m.t, v: a.vid};
        if(m.t === 'recfetch' || m.t === 'recthumb') out.f = String(m.f || '').slice(0, 80);
        if(m.t === 'recack') out.seq = Math.round(Number(m.seq));
        if(m.t === 'rec_list' && m.m === 's') out.m = 's';   // v234: clipes do sentinela
        return send(car, out);
      }
      // v176: ACESSO REMOTO (só sessões abertas pelo painel de administrador com o código do cliente)
      if(a.remote){
        if(!car) return send(ws, {t: 'offline'});
        if(m.t === 'rreq') return send(car, {t: 'rreq', v: a.vid, admin: a.admin, ice: await iceServers(this.env)});
        if(m.t === 'ranswer' && typeof m.sdp === 'string') return send(car, {t: 'ranswer', v: a.vid, sdp: m.sdp.slice(0, 20000)});
        if(m.t === 'rin') return send(car, {t: 'rin', v: a.vid, k: String(m.k || '').slice(0, 12), x: Number(m.x), y: Number(m.y),
          x2: Number(m.x2), y2: Number(m.y2), ms: Math.max(0, Math.min(3000, Math.round(Number(m.ms) || 0))), txt: String(m.txt || '').slice(0, 300)});
        if(m.t === 'rstop') return send(car, {t: 'rstop', v: a.vid});
        return;
      }
      if(m.t === 'start' && a.cam === false) return send(ws, {t: 'error', msg: 'Câmeras não liberadas para este carro'});
      if(m.t === 'start'){
        if(!car) return send(ws, {t: 'offline'});
        send(car, {t: 'start', v: a.vid, cam: String(m.cam || 'auto').slice(0, 20), size: String(m.size || 'auto').slice(0, 12), codec: String(m.codec || 'auto').slice(0, 8), ice: await iceServers(this.env)});
      } else if(m.t === 'cam'){
        if(car) send(car, {t: 'cam', v: a.vid, cam: String(m.cam || 'auto').slice(0, 20), size: String(m.size || 'auto').slice(0, 12)});
      } else if(m.t === 'answer' && typeof m.sdp === 'string'){
        if(car) send(car, {t: 'answer', v: a.vid, sdp: m.sdp.slice(0, 20000)});
      } else if(m.t === 'stop'){
        if(car) send(car, {t: 'stop', v: a.vid});
      } else if(m.t === 'mic'){
        if(a.cam === false) return send(ws, {t: 'mic', on: false, ok: false, msg: 'Câmeras não liberadas para este carro'});
        if(car) send(car, {t: 'mic', v: a.vid, on: m.on === true});
      }
    }
  }

  async gone(ws){
    const a = ws.deserializeAttachment() || {};
    if(a.role === 'car'){
      if(!a.replaced && this.cars(ws).length === 0) for(const v of this.viewers()) send(v, {t: 'offline'});
    } else if(a.role === 'viewer'){
      // Celular saiu: avisa o carro pra encerrar aquela transmissão (e desligar a câmera se for o último).
      const car = this.car();
      if(car && this.ctx.getWebSockets('v:' + a.vid).filter(w => w !== ws).length === 0) send(car, {t: a.remote ? 'rstop' : 'stop', v: a.vid});
    }
  }
  async webSocketClose(ws, code, reason){ await this.gone(ws); try{ ws.close(code, reason); }catch(e){} }
  async webSocketError(ws){ await this.gone(ws); }
}
