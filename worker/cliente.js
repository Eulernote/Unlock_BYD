// ============================================================================
//  App do CLIENTE (PWA em /c) + vínculo carro ↔ celular
//
//  KV:
//    mon:<carId>   {on, clients:[user], by, at}     monitoramento liberado pela equipe
//    cli:<user>    {hash, cars:[carId], reg, consentAt}
//    pair:<code>   {car, by, at}  (expira em 10 min, uso único)
//
//  O login do cliente é totalmente separado do login da equipe: o token tem outro formato
//  ("c|user|exp") e não passa no verifyToken do painel (que só aceita USERS).
//  As câmeras ao vivo entram depois do teste da v59 no carro; aqui fica a base (login + vínculo).
// ============================================================================
import { ICON_180, ICON_192, ICON_512 } from './cliente-icons.js';
import { TELE_UI_JS } from './tele.js';
import { vapidPublic, addSub, takePending, notifyUser } from './push.js';
export { CarHub } from './hub.js';

const CLIENT_TOKEN_TTL_MS = 1000 * 60 * 60 * 24 * 30;  // 30 dias: cara de app, sem pedir senha toda hora
const PAIR_TTL_S = 600;                                 // código de vínculo vale 10 min
const RESET_TTL_S = 24 * 60 * 60;   // código de nova senha vale 24 h
const RESET_MAX_TRIES = 5;
const PAIR_ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789'; // sem 0/O/1/I/L pra não confundir

function cleanUser(u){ return String(u || '').trim().toLowerCase(); }
function validUser(u){ return u.length >= 3 && u.length <= 60 && /^[a-z0-9._@+-]+$/.test(u); }
function isEmail(u){ return /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(String(u || '')); }
function cleanCode(c){ return String(c || '').toUpperCase().replace(/[^A-Z0-9]/g, ''); }

async function getMon(env, id){ return (await env.KV.get('mon:' + id, {type:'json'})) || {on:false, clients:[]}; }
// on = câmeras ao vivo · ctl = controles do carro (liberados separadamente). Qualquer um dos dois abre o vínculo e a conexão.
const monAny = (m) => !!(m && (m.on || m.ctl));
async function putMon(env, id, m){ await env.KV.put('mon:' + id, JSON.stringify(m)); }
async function getCli(env, u){ return await env.KV.get('cli:' + u, {type:'json'}); }
async function putCli(env, u, c){ await env.KV.put('cli:' + u, JSON.stringify(c)); }

async function makeClientToken(H, secret, user){
  const body = 'c|' + user + '|' + (Date.now() + CLIENT_TOKEN_TTL_MS);
  return btoa(body) + '.' + (await H.hmacHex(secret, body));
}
async function verifyClientToken(H, secret, token){
  try{
    const parts = String(token || '').split('.');
    if(parts.length !== 2) return null;
    const body = atob(parts[0]);
    if(parts[1] !== await H.hmacHex(secret, body)) return null;
    const f = body.split('|');
    if(f.length !== 3 || f[0] !== 'c') return null;
    if(!(Number(f[2]) > Date.now())) return null;
    return f[1];
  }catch(e){ return null; }
}
async function clientUser(H, env, request){
  const a = request.headers.get('Authorization') || '';
  return await verifyClientToken(H, env.SECRET, a.replace(/^Bearer\s+/i, ''));
}
const clientHash = (H, env, user, pass) => H.hashPw(env.SECRET, 'c:' + user, pass);

function newCode(){
  const b = new Uint8Array(8); crypto.getRandomValues(b);
  let s = ''; for(const x of b) s += PAIR_ALPHABET[x % PAIR_ALPHABET.length];
  return s.slice(0, 4) + '-' + s.slice(4);
}

function b64png(b64){
  const bin = atob(b64); const u = new Uint8Array(bin.length);
  for(let i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);
  return new Response(u, {headers:{'content-type':'image/png', 'cache-control':'public, max-age=604800'}});
}

// ---------------------------------------------------------------------------
//  Rotas da EQUIPE (já autenticada no painel): liga monitoramento, gera código, remove celular
// ---------------------------------------------------------------------------
export async function handleMonitorStaff(request, env, p, user, H){
  if(p === '/api/tele'){
    if(!user) return H.json({error:'unauth'}, 401);
    if(!env.CAR_HUB) return H.json({last:null, rows:[]});
    const u = new URL(request.url), id = String(u.searchParams.get('id') || '');
    return env.CAR_HUB.get(env.CAR_HUB.idFromName(id)).fetch('https://hub/tele?h=' + encodeURIComponent(u.searchParams.get('h') || '24'));
  }
  if(!(p === '/api/monitor' || p === '/api/pair-code' || p === '/api/monitor-unlink')) return null;
  if(!user) return H.json({error:'unauth'}, 401);
  const url = new URL(request.url);

  if(p === '/api/monitor' && request.method === 'GET'){
    const id = String(url.searchParams.get('id') || '');
    const m = await getMon(env, id);
    // Carros liberados antes do campo c.mon existir: sincroniza ao abrir a ficha no painel.
    try{ const c = await H.getCar(env, id); if(c && (c.mon === true) !== monAny(m)){ c.mon = monAny(m); await H.putCar(env, c); } }catch(e){}
    const resets = {};
    for(const u of (m.clients || [])){ try{ const r = await env.KV.get('reset:' + u, {type:'json'}); if(r) resets[u] = {code: r.code, at: r.at}; }catch(e){} }
    return H.json({on: !!m.on, ctl: !!m.ctl, clients: m.clients || [], resets});
  }
  const b = await request.json().catch(() => ({}));
  const id = String(b.id || '').trim();
  const c = await H.getCar(env, id);
  if(!c) return H.json({error:'car'}, 404);
  const m = await getMon(env, id);

  if(p === '/api/monitor' && request.method === 'POST'){
    let acao = '';
    if(typeof b.on === 'boolean'){ m.on = b.on; acao = m.on ? 'Câmeras ao vivo liberadas' : 'Câmeras ao vivo desligadas'; }
    if(typeof b.ctl === 'boolean'){ m.ctl = b.ctl; acao = m.ctl ? 'Controles do carro liberados' : 'Controles do carro desligados'; }
    m.by = user; m.at = Date.now();
    await putMon(env, id, m);
    c.mon = monAny(m);   // vai junto no /api/register: o carro só conecta no hub se câmeras ou controles estiverem liberados
    if(acao) c.log.push({acao, by: user, when: H.fmt(Date.now()), cls: (b.on === true || b.ctl === true) ? 'a-act' : 'a-rev'});
    await H.putCar(env, c);
    return H.json({ok:true, on:!!m.on, ctl:!!m.ctl});
  }
  if(p === '/api/pair-code' && request.method === 'POST'){
    if(!monAny(m)) return H.json({error:'Monitoramento desligado para este carro'}, 400);
    const code = newCode();
    await env.KV.put('pair:' + cleanCode(code), JSON.stringify({car:id, by:user, at:Date.now()}), {expirationTtl: PAIR_TTL_S});
    return H.json({code: code, exp: Date.now() + PAIR_TTL_S * 1000});
  }
  if(p === '/api/monitor-unlink' && request.method === 'POST'){
    const u = cleanUser(b.user);
    m.clients = (m.clients || []).filter(x => x !== u);
    await putMon(env, id, m);
    const cli = await getCli(env, u);
    if(cli){ cli.cars = (cli.cars || []).filter(x => x !== id); await putCli(env, u, cli); }
    c.log.push({acao: 'Celular desvinculado: ' + u, by: user, when: H.fmt(Date.now()), cls: 'a-rev'});
    await H.putCar(env, c);
    return H.json({ok:true});
  }
  return H.json({error:'method'}, 405);
}

// ---------------------------------------------------------------------------
//  Conexão do CARRO com o hub (sem login, como o /api/register): só se o monitoramento estiver liberado
// ---------------------------------------------------------------------------
export async function handleCarWs(request, env, p, H){
  // v245: o carro envia os bytes de um clipe num POST separado (fora do websocket) — ver hub.recStream.
  // A autorização é o próprio rid (12 bytes aleatórios, uso único, vale 30 s), pedido pelo hub ao carro.
  if(p.indexOf('/hub/push/') === 0 && request.method === 'POST'){
    if(!env.CAR_HUB) return new Response('hub indisponível', {status: 503});
    const pp = p.split('/'); const id = decodeURIComponent(pp[3] || ''); const rid = pp[4] || '';
    if(!id || !/^[a-f0-9]{24}$/.test(rid)) return new Response('pedido inválido', {status: 400});
    return env.CAR_HUB.get(env.CAR_HUB.idFromName(id)).fetch(new Request('https://hub/push?rid=' + rid, {method: 'POST', body: request.body, headers: {'Content-Type': 'application/octet-stream'}}));
  }
  if(p !== '/ws/car') return null;
  if(!env.CAR_HUB) return H.json({error:'hub indisponível'}, 503);
  if(request.headers.get('Upgrade') !== 'websocket') return H.json({error:'websocket'}, 426);
  const id = String(new URL(request.url).searchParams.get('id') || '').trim();
  const c = id ? await H.getCar(env, id) : null;
  if(!c || c.status !== 'active') return H.json({error:'car'}, 403);
  const m = await getMon(env, id);
  if(!monAny(m)) return H.json({error:'Monitoramento desligado'}, 403);
  const hdr = new Headers(request.headers); hdr.set('X-Role', 'car');
  return env.CAR_HUB.get(env.CAR_HUB.idFromName(id)).fetch(new Request(request.url, {headers: hdr}));
}

// ---------------------------------------------------------------------------
//  Rotas do CARRO para o vínculo (sem login, autenticado pelo carId como /api/pos).
//  O vínculo agora nasce no carro: ele gera o código, liga monitoramento/controles
//  e lista/exclui os celulares vinculados.
// ---------------------------------------------------------------------------
export async function handleCarLink(request, env, p, H){
  if(p.indexOf('/api/car-') !== 0) return null;
  const url = new URL(request.url);
  let b = {};
  if(request.method === 'POST') b = await request.json().catch(() => ({}));
  const id = String((request.method === 'POST' ? b.id : url.searchParams.get('id')) || '').trim();
  if(!id) return H.json({error:'id'}, 400);
  const c = await H.getCar(env, id);
  if(!c) return H.json({error:'car'}, 404);
  // Segredo por carro: se o carro já tem um emitido, exige que bata (bloqueia quem só sabe o carId).
  const sec = await env.KV.get('secret:' + id);
  if(sec){
    const given = request.method === 'POST' ? String(b.secret || '') : String(url.searchParams.get('secret') || '');
    if(given !== sec) return H.json({error:'secret'}, 401);
  }
  const m = await getMon(env, id);

  if(p === '/api/car-devices' && request.method === 'GET'){
    return H.json({on: !!m.on, ctl: !!m.ctl, clients: (m.clients || []), active: c.status === 'active'});
  }
  if(p === '/api/car-monitor' && request.method === 'POST'){
    let acao = '';
    if(typeof b.on === 'boolean'){ m.on = b.on; acao = m.on ? 'Monitoramento ligado (pelo carro)' : 'Monitoramento desligado (pelo carro)'; }
    if(typeof b.ctl === 'boolean'){ m.ctl = b.ctl; acao = m.ctl ? 'Controles liberados (pelo carro)' : 'Controles desligados (pelo carro)'; }
    m.by = 'carro'; m.at = Date.now();
    await putMon(env, id, m);
    c.mon = monAny(m); c.log = c.log || [];
    if(acao) c.log.push({acao, by:'carro', when:H.fmt(Date.now()), cls:(b.on === true || b.ctl === true) ? 'a-act' : 'a-rev'});
    await H.putCar(env, c);
    return H.json({ok:true, on: !!m.on, ctl: !!m.ctl});
  }
  // v177: código de sessão do ACESSO REMOTO gerado na própria central (mesmas regras do app do cliente)
  if((p === '/api/car-remote-code' || p === '/api/car-remote-cancel') && request.method === 'POST'){
    const velho = await env.KV.get('rcar:' + id);
    if(velho){ await env.KV.delete('rcode:' + velho); await env.KV.delete('rcar:' + id); }
    if(p === '/api/car-remote-cancel') return H.json({ok: true});
    let code = '';
    for(let k = 0; k < 6 && !code; k++){
      const r = new Uint32Array(1); crypto.getRandomValues(r);
      const cc = String(100000 + (r[0] % 900000));
      if(!(await env.KV.get('rcode:' + cc))) code = cc;
    }
    if(!code) return H.json({error:'Tente de novo em instantes.'}, 503);
    await env.KV.put('rcode:' + code, JSON.stringify({car: id, user: 'carro', at: Date.now()}), {expirationTtl: 600});
    await env.KV.put('rcar:' + id, code, {expirationTtl: 600});
    return H.json({code, ttl: 600});
  }
  if(p === '/api/car-pair-code' && request.method === 'POST'){
    if(c.status !== 'active') return H.json({error:'Carro não está ativado'}, 400);
    if(!monAny(m)){ m.on = true; m.ctl = true; m.by = 'carro'; m.at = Date.now(); await putMon(env, id, m); c.mon = true; await H.putCar(env, c); }
    const code = newCode();
    await env.KV.put('pair:' + cleanCode(code), JSON.stringify({car:id, by:'carro', at:Date.now()}), {expirationTtl: PAIR_TTL_S});
    return H.json({code: code, exp: Date.now() + PAIR_TTL_S * 1000});
  }
  if(p === '/api/car-device-remove' && request.method === 'POST'){
    const u = cleanUser(b.user);
    m.clients = (m.clients || []).filter(x => x !== u);
    await putMon(env, id, m);
    const cli = await getCli(env, u);
    if(cli){ cli.cars = (cli.cars || []).filter(x => x !== id); await putCli(env, u, cli); }
    c.log = c.log || [];
    c.log.push({acao:'Celular desvinculado (pelo carro): ' + u, by:'carro', when:H.fmt(Date.now()), cls:'a-rev'});
    await H.putCar(env, c);
    return H.json({ok:true});
  }
  return H.json({error:'method'}, 405);
}

// ---------------------------------------------------------------------------
//  Rotas do CLIENTE (/c...)
// ---------------------------------------------------------------------------
export async function handleClient(request, env, p, H){
  if(p !== '/c' && p.indexOf('/c/') !== 0) return null;
  const GET = request.method === 'GET' || request.method === 'HEAD';

  if(GET && (p === '/c' || p === '/c/' || p === '/c/index.html'))
    return new Response(CLIENT_HTML, {headers:{'content-type':'text/html; charset=utf-8', 'cache-control':'no-cache'}});
  if(GET && p === '/c/manifest.webmanifest')
    return new Response(JSON.stringify(MANIFEST), {headers:{'content-type':'application/manifest+json; charset=utf-8', 'cache-control':'no-cache'}});
  if(GET && p === '/c/sw.js')
    return new Response(SW_JS, {headers:{'content-type':'text/javascript; charset=utf-8', 'cache-control':'no-cache', 'service-worker-allowed':'/c/'}});
  if(GET && (p === '/c/apple-touch-icon.png' || p === '/c/icon-180.png')) return b64png(ICON_180);
  if(GET && p === '/c/icon-192.png') return b64png(ICON_192);
  if(GET && p === '/c/icon-512.png') return b64png(ICON_512);

  // --- papel de parede: o carro baixa a imagem (base64) escolhida pelo cliente (sem login, pelo id) ---
  if(GET && p === '/c/api/wall-img'){
    const id = String(new URL(request.url).searchParams.get('car') || '');
    const img = id ? await env.KV.get('wall:'+id) : null;
    return new Response(img || '', {headers:{'content-type':'text/plain; charset=utf-8', 'cache-control':'no-cache'}});
  }

  // --- câmeras ao vivo: celular conecta no hub do carro ---
  if(p === '/c/ws'){
    if(!env.CAR_HUB) return H.json({error:'hub indisponível'}, 503);
    if(request.headers.get('Upgrade') !== 'websocket') return H.json({error:'websocket'}, 426);
    const url = new URL(request.url);
    const user = await verifyClientToken(H, env.SECRET, url.searchParams.get('t') || '');
    const carId = String(url.searchParams.get('car') || '');
    if(!user) return H.json({error:'unauth'}, 401);
    const [cli, m, car] = await Promise.all([getCli(env, user), getMon(env, carId), H.getCar(env, carId)]);
    if(!cli || (cli.cars || []).indexOf(carId) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    if(!monAny(m) || !car || car.status !== 'active') return H.json({error:'Monitoramento não liberado para este carro'}, 403);
    const rnd = new Uint8Array(4); crypto.getRandomValues(rnd);
    const vid = user + '~' + [...rnd].map(x => x.toString(16).padStart(2, '0')).join('');
    const hdr = new Headers(request.headers); hdr.set('X-Role', 'viewer'); hdr.set('X-Viewer', vid); hdr.set('X-Cam', m.on ? '1' : '0'); hdr.set('X-Ctl', m.ctl ? '1' : '0');
    return env.CAR_HUB.get(env.CAR_HUB.idFromName(carId)).fetch(new Request(request.url, {headers: hdr}));
  }

  // v244: clipe das gravações por HTTP (o navegador toca enquanto chega, avança/volta, e o download vai em
  // segundo plano pelo gerenciador de downloads do celular). O link usa um tíquete curto (não o login).
  if(p.indexOf('/c/rec/') === 0 && (request.method === 'GET' || request.method === 'HEAD')){
    if(!env.CAR_HUB) return new Response('hub indisponível', {status: 503});
    const k = p.split('/')[3] || '';
    const tk = /^[a-f0-9]{24}$/.test(k) ? await env.KV.get('rt:' + k, {type:'json'}) : null;
    if(!tk) return new Response('Link expirado. Abra o clipe de novo pelo painel.', {status: 403});
    const u = new URL(request.url);
    const hub = new URL('https://hub/recstream');
    hub.searchParams.set('f', tk.f); hub.searchParams.set('car', tk.car); if(u.searchParams.get('dl') === '1') hub.searchParams.set('dl', '1');
    const hdr = new Headers(); const rg = request.headers.get('Range'); if(rg) hdr.set('Range', rg);
    return env.CAR_HUB.get(env.CAR_HUB.idFromName(tk.car)).fetch(new Request(hub.toString(), {headers: hdr}));
  }

  if(p.indexOf('/c/api/') !== 0) return H.json({error:'not found'}, 404);

  // --- vincular: código (gerado no painel) + cria/usa login ---
  if(p === '/c/api/pair' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const code = cleanCode(b.code), user = cleanUser(b.user), pass = String(b.pass || '');
    if(code.length !== 8) return H.json({error:'Código inválido'}, 400);
    if(!validUser(user) || !isEmail(user)) return H.json({error:'Use um e-mail válido como login (é por ele que você recupera a senha)'}, 400);
    if(pass.length < 8) return H.json({error:'A senha precisa ter pelo menos 8 caracteres'}, 400);
    if(b.consent !== true) return H.json({error:'É preciso aceitar o termo de privacidade'}, 400);
    const pr = await env.KV.get('pair:' + code, {type:'json'});
    if(!pr) return H.json({error:'Código inválido ou expirado. Peça um novo à Upgrade Lab.'}, 400);
    const car = await H.getCar(env, pr.car);
    const m = await getMon(env, pr.car);
    if(!car || !monAny(m)) return H.json({error:'Monitoramento não está liberado para este carro'}, 400);
    const h = await clientHash(H, env, user, pass);
    let cli = await getCli(env, user);
    if(cli && cli.hash !== h) return H.json({error:'Este usuário já existe e a senha não confere'}, 401);
    const now = Date.now();
    if(!cli) cli = {hash:h, cars:[], reg:now};
    if(cli.cars.indexOf(pr.car) < 0) cli.cars.push(pr.car);
    cli.consentAt = now;
    await putCli(env, user, cli);
    m.clients = m.clients || [];
    if(m.clients.indexOf(user) < 0) m.clients.push(user);
    await putMon(env, pr.car, m);
    await env.KV.delete('pair:' + code);
    try{
      car.log.push({acao:'Celular vinculado: ' + user, by:'cliente', when:H.fmt(now), cls:'a-act'});
      await H.putCar(env, car);
    }catch(e){}
    return H.json({token: await makeClientToken(H, env.SECRET, user), user: user});
  }

  // --- esqueci a senha: 1) pede (gera código p/ a equipe)  2) confere o código  3) grava a senha nova ---
  if(p === '/c/api/reset-request' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const user = cleanUser(b.user);
    // Resposta sempre igual: não revela se o usuário existe.
    const cli = validUser(user) ? await getCli(env, user) : null;
    // O código vai só para o e-mail do cliente (login = e-mail), nunca para o nosso painel.
    if(cli && isEmail(user)){
      const prev = await env.KV.get('reset:' + user, {type:'json'});
      // Evita gerar um código novo a cada toque (o anterior continua valendo por 24 h).
      if(!prev || Date.now() - (prev.at || 0) > 10 * 60 * 1000){
        const rnd = new Uint32Array(1); crypto.getRandomValues(rnd);
        const code = String(100000 + (rnd[0] % 900000));  // 6 dígitos
        await env.KV.put('reset:' + user, JSON.stringify({code, at: Date.now(), tries: 0}), {expirationTtl: RESET_TTL_S});
        const html = '<div style="font-family:system-ui,Arial,sans-serif;font-size:15px;color:#0d1b17;line-height:1.5">'
          + '<p>Olá.</p>'
          + '<p>Seu código para criar uma nova senha no app da Upgrade Lab é:</p>'
          + '<p style="font-size:30px;font-weight:700;letter-spacing:5px;margin:16px 0;color:#0b7a5f">'+code+'</p>'
          + '<p>Ele vale por 24 horas e só pode ser usado uma vez. Se você não pediu isso, ignore este e-mail — sua senha continua a mesma.</p>'
          + '</div>';
        try{ await H.sendMail(env, user, 'Código para criar nova senha — Upgrade Lab', html); }
        catch(e){ await env.KV.delete('reset:' + user); return H.json({error:'Não consegui enviar o e-mail agora. Tente de novo em instantes.'}, 502); }
      }
    }
    return H.json({ok: true});
  }
  if(p === '/c/api/reset-verify' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const user = cleanUser(b.user), code = String(b.code || '').replace(/\D/g, '');
    const r = user ? await env.KV.get('reset:' + user, {type:'json'}) : null;
    if(!r) return H.json({error: 'Código inválido ou expirado. Peça um novo.'}, 400);
    if(r.code !== code){
      r.tries = (r.tries || 0) + 1;
      if(r.tries >= RESET_MAX_TRIES){ await env.KV.delete('reset:' + user); return H.json({error: 'Código errado muitas vezes. Peça um novo código.'}, 400); }
      await env.KV.put('reset:' + user, JSON.stringify(r), {expirationTtl: RESET_TTL_S});
      return H.json({error: 'Código incorreto. Restam ' + (RESET_MAX_TRIES - r.tries) + ' tentativas.'}, 400);
    }
    // Código certo: libera a troca por 15 min (token assinado, uso único junto com o código).
    const exp = Date.now() + 15 * 60 * 1000;
    const body = 'r|' + user + '|' + r.code + '|' + exp;
    return H.json({rt: btoa(body) + '.' + (await H.hmacHex(env.SECRET, body))});
  }
  if(p === '/c/api/reset-set' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const pass = String(b.pass || '');
    let user = null, code = null;
    try{
      const parts = String(b.rt || '').split('.'); const body = atob(parts[0]);
      if(parts.length === 2 && parts[1] === await H.hmacHex(env.SECRET, body)){
        const f = body.split('|'); if(f[0] === 'r' && Number(f[3]) > Date.now()){ user = f[1]; code = f[2]; }
      }
    }catch(e){}
    if(!user) return H.json({error: 'O tempo para trocar a senha acabou. Comece de novo.'}, 400);
    const r = await env.KV.get('reset:' + user, {type:'json'});
    if(!r || r.code !== code) return H.json({error: 'Este código já foi usado. Peça um novo.'}, 400);
    if(pass.length < 8) return H.json({error: 'A senha precisa ter pelo menos 8 caracteres'}, 400);
    const cli = await getCli(env, user);
    if(!cli) return H.json({error: 'Usuário não encontrado'}, 400);
    cli.hash = await clientHash(H, env, user, pass); cli.resetAt = Date.now();
    await putCli(env, user, cli);
    await env.KV.delete('reset:' + user);
    for(const id of (cli.cars || [])){
      try{ const c = await H.getCar(env, id); if(c){ c.log.push({acao: 'Cliente ' + user + ' criou senha nova', by: 'cliente', when: H.fmt(Date.now()), cls: 'a-act'}); await H.putCar(env, c); } }catch(e){}
    }
    return H.json({token: await makeClientToken(H, env.SECRET, user), user: user});
  }

  if(p === '/c/api/login' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const user = cleanUser(b.user), pass = String(b.pass || '');
    const cli = user ? await getCli(env, user) : null;
    if(!cli || cli.hash !== await clientHash(H, env, user, pass)) return H.json({error:'Usuário ou senha inválidos'}, 401);
    return H.json({token: await makeClientToken(H, env.SECRET, user), user: user});
  }

  // --- notificações: chave pública e mensagens pendentes (o service worker busca sem login, pela chave do endpoint) ---
  if(p === '/c/api/push-key' && request.method === 'GET') return H.json({key: await vapidPublic(env)});
  if(p === '/c/api/push-pending' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    return H.json({msgs: await takePending(env, b.endpoint)});
  }

  const user = await clientUser(H, env, request);
  if(!user) return H.json({error:'unauth'}, 401);
  const cli = await getCli(env, user);
  if(!cli) return H.json({error:'unauth'}, 401);

  if(p === '/c/api/me' && request.method === 'GET'){
    const cars = [];
    for(const id of (cli.cars || [])){
      const [c, m, seen] = await Promise.all([H.getCar(env, id), getMon(env, id), H.getSeen(env, id)]);
      // Só mostra carros em que ele continua na lista (a equipe pode ter removido) e que estão ativos.
      if(!c || (m.clients || []).indexOf(user) < 0) continue;
      let online = false, bat = null, ac = null;
      if(env.CAR_HUB && monAny(m)){ try{ const r = await env.CAR_HUB.get(env.CAR_HUB.idFromName(id)).fetch('https://hub/status'); const j = await r.json(); online = !!j.online; bat = j.bat || null; if(bat && j.vig) bat.vig = j.vig.s; ac = j.ac || null; }catch(e){} }
      const trips = (await env.KV.get('trip:'+id, {type:'json'})) || {};
      cars.push({id:id, nome:c.nome, camRot: c.camRot || {}, active: c.status === 'active', monitor: !!m.on, controls: !!m.ctl, seen: seen || c.seen || 0, online: online, bat: bat, ac: ac, trips: trips, tripMode: (c.tripMode === 'acc' ? 'acc' : 'move')});
    }
    return H.json({user:user, cars:cars});
  }

  if(p === '/c/api/trips' && request.method === 'GET'){
    const u = new URL(request.url), id = String(u.searchParams.get('car') || '');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    const trips = (await env.KV.get('trips:'+id, {type:'json'})) || [];
    return H.json({trips: trips});
  }

  // v176: ACESSO REMOTO — o cliente gera um código de uso único (10 min) e passa para a Upgrade Lab
  // v244: tíquete para tocar/baixar um clipe por HTTP (vale 6 h, só aquele clipe daquele carro)
  if(p === '/c/api/rec-ticket' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), f = String(b.f || '').slice(0, 80);
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    if(!m.on) return H.json({error:'Câmeras não liberadas para este carro'}, 403);
    if(!/^(S\/)?\d{4}-\d{2}-\d{2}\/[\w.-]+\.mp4$/.test(f)) return H.json({error:'clipe inválido'}, 400);
    const rnd = new Uint8Array(12); crypto.getRandomValues(rnd);
    const k = [...rnd].map(x => x.toString(16).padStart(2, '0')).join('');
    await env.KV.put('rt:' + k, JSON.stringify({car: id, f, u: user}), {expirationTtl: 21600});
    const nome = 'Gravacao_' + f.replace(/^S\//, 'Sentinela_').replace(/\//g, '_');
    return H.json({url: '/c/rec/' + k + '/' + encodeURIComponent(nome)});
  }

  if((p === '/c/api/remote-code' || p === '/c/api/remote-cancel') && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || '');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    const velho = await env.KV.get('rcar:' + id);
    if(velho){ await env.KV.delete('rcode:' + velho); await env.KV.delete('rcar:' + id); }
    if(p === '/c/api/remote-cancel') return H.json({ok: true});
    let code = '';
    for(let k = 0; k < 6 && !code; k++){
      const r = new Uint32Array(1); crypto.getRandomValues(r);
      const c = String(100000 + (r[0] % 900000));
      if(!(await env.KV.get('rcode:' + c))) code = c;
    }
    if(!code) return H.json({error:'Tente de novo em instantes.'}, 503);
    await env.KV.put('rcode:' + code, JSON.stringify({car: id, user, at: Date.now()}), {expirationTtl: 600});
    await env.KV.put('rcar:' + id, code, {expirationTtl: 600});
    return H.json({code, ttl: 600});
  }

  // v169: limpar o histórico de percursos de UM modo (move = por viagem, acc = por ignição)
  if(p === '/c/api/trips-clear' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), mode = (b.mode === 'acc' ? 'acc' : 'move');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    const arr = (await env.KV.get('trips:'+id, {type:'json'})) || [];
    const rest = arr.filter(t => (t.mode || 'move') !== mode);
    await env.KV.put('trips:'+id, JSON.stringify(rest), {expirationTtl: 15552000});
    return H.json({ok:true, removed: arr.length - rest.length, trips: rest});
  }

  // v228: girar/espelhar a imagem de uma câmera (salvo por carro). Ex.: a ré do Geely EX2 Max vem de cabeça para baixo.
  if(p === '/c/api/cam-rot' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), cam = String(b.cam || '').slice(0, 24), rot = ['0','180','0m','180m'].indexOf(String(b.rot)) >= 0 ? String(b.rot) : '0';
    const m = await getMon(env, id);
    if(!cam || (cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    const c = await H.getCar(env, id);
    if(!c) return H.json({error:'carro não encontrado'}, 404);
    c.camRot = Object.assign({}, c.camRot || {}); if(rot === '0') delete c.camRot[cam]; else c.camRot[cam] = rot;
    await H.putCar(env, c);
    return H.json({ok:true, camRot: c.camRot});
  }
  if(p === '/c/api/trip-mode' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), mode = (b.mode === 'acc' ? 'acc' : 'move');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    const c = await H.getCar(env, id);
    if(!c) return H.json({error:'carro não encontrado'}, 404);
    c.tripMode = mode;
    await H.putCar(env, c);
    return H.json({ok:true, mode: mode});
  }

  if(p === '/c/api/push-sub' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    if(!(await addSub(env, user, b.sub))) return H.json({error:'inscrição inválida'}, 400);
    await notifyUser(env, user, '🔔 Notificações ativadas', 'Você vai receber aqui os avisos de bateria 12V baixa e do modo guardião.', 'hello');
    return H.json({ok:true});
  }

  if(p === '/c/api/tele' && request.method === 'GET'){
    const u = new URL(request.url), id = String(u.searchParams.get('car') || '');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    if(!env.CAR_HUB) return H.json({last:null, rows:[]});
    return env.CAR_HUB.get(env.CAR_HUB.idFromName(id)).fetch('https://hub/tele?h=' + encodeURIComponent(u.searchParams.get('h') || '24'));
  }

  if(p === '/c/api/unlink' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || '');
    cli.cars = (cli.cars || []).filter(x => x !== id);
    await putCli(env, user, cli);
    const m = await getMon(env, id);
    m.clients = (m.clients || []).filter(x => x !== user);
    await putMon(env, id, m);
    return H.json({ok:true});
  }

  if(p === '/c/api/trip-reset' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), which = b.trip === 'b' ? 'b' : 'a';
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    let bat = null;
    if(env.CAR_HUB){ try{ const r = await env.CAR_HUB.get(env.CAR_HUB.idFromName(id)).fetch('https://hub/status'); const j = await r.json(); bat = j.bat || null; }catch(e){} }
    const odo = bat ? bat.odo : null;
    // Sem leitura do odômetro ainda? Não grava base (senão o trip ficaria errado/zerado). Pede pra tentar já já.
    if(odo == null) return H.json({error:'Sem leitura do odômetro ainda — tente de novo em instantes.'}, 503);
    const trips = (await env.KV.get('trip:'+id, {type:'json'})) || {};
    const n = (x) => (typeof x === 'number' && isFinite(x)) ? x : null;
    trips[which] = odo;                              // base de km (odômetro)
    trips[which+'Kwh'] = n(bat.kwh);                 // base de kWh (consumo de vida)
    trips[which+'Soc'] = n(bat.socUsedLife);         // base de bateria-usada (vida)
    trips[which+'Ms']  = n(bat.driveMsLife);         // base de tempo-dirigindo (vida)
    trips[which+'Ts']  = Date.now();                 // quando zerou
    await env.KV.put('trip:'+id, JSON.stringify(trips));
    return H.json({ok:true, trips:trips});
  }

  if(p === '/c/api/review' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), on = b.on === true;
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0 || !m.ctl) return H.json({error:'unauth'}, 401);
    await env.KV.put('review:'+id, JSON.stringify({on:on, by:user, at:Date.now()}), {expirationTtl: 30*86400});
    return H.json({ok:true});
  }

  if(p === '/c/api/wall-upload' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || '');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0 || !m.ctl) return H.json({error:'unauth'}, 401);
    const img = String(b.img || '');
    if(img.length < 100 || img.length > 6000000) return H.json({error:'imagem inválida'}, 400);
    const ts = Date.now(), k = 'wallimg:'+id+':'+ts;
    const thumb = String(b.thumb || '').slice(0, 40000);
    const orient = (b.orient === 'port') ? 'port' : 'land';
    const w = Number(b.w) || 0, h = Number(b.h) || 0;
    await env.KV.put(k, img, {expirationTtl: 60*86400});
    await env.KV.put('wall:'+id, img, {expirationTtl: 60*86400});     // atual (o carro baixa esta)
    let hist = (await env.KV.get('wallhist:'+id, {type:'json'})) || [];
    hist.unshift({k, ts, orient, w, h, thumb});
    if(hist.length > 12){ for(const old of hist.slice(12)){ try{ await env.KV.delete(old.k); }catch(e){} } hist = hist.slice(0, 12); }
    await env.KV.put('wallhist:'+id, JSON.stringify(hist), {expirationTtl: 60*86400});
    return H.json({ok:true, k});
  }

  if(p === '/c/api/wall-list' && request.method === 'GET'){
    const u = new URL(request.url), id = String(u.searchParams.get('car') || '');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0) return H.json({error:'unauth'}, 401);
    const hist = (await env.KV.get('wallhist:'+id, {type:'json'})) || [];
    const cur = await env.KV.get('wall:'+id);
    let curK = '';
    for(const e of hist){ const im = await env.KV.get(e.k); if(im && im === cur){ curK = e.k; break; } }
    return H.json({items: hist.map(e => ({k:e.k, ts:e.ts, orient:e.orient, w:e.w, h:e.h, thumb:e.thumb})), current: curK});
  }

  if(p === '/c/api/wall-apply' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), k = String(b.k || '');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0 || !m.ctl) return H.json({error:'unauth'}, 401);
    if(k.indexOf('wallimg:'+id+':') !== 0) return H.json({error:'imagem inválida'}, 400);
    const img = await env.KV.get(k);
    if(!img) return H.json({error:'imagem não existe mais'}, 404);
    await env.KV.put('wall:'+id, img, {expirationTtl: 60*86400});
    return H.json({ok:true});
  }

  if(p === '/c/api/wall-del' && request.method === 'POST'){
    const b = await request.json().catch(() => ({}));
    const id = String(b.car || ''), k = String(b.k || '');
    const m = await getMon(env, id);
    if((cli.cars || []).indexOf(id) < 0 || (m.clients || []).indexOf(user) < 0 || !m.ctl) return H.json({error:'unauth'}, 401);
    let hist = (await env.KV.get('wallhist:'+id, {type:'json'})) || [];
    hist = hist.filter(e => e.k !== k);
    try{ await env.KV.delete(k); }catch(e){}
    await env.KV.put('wallhist:'+id, JSON.stringify(hist), {expirationTtl: 60*86400});
    return H.json({ok:true});
  }

  return H.json({error:'not found'}, 404);
}

// ---------------------------------------------------------------------------
//  PWA
// ---------------------------------------------------------------------------
const MANIFEST = {
  name: 'Upgrade Lab',
  short_name: 'Upgrade Lab',
  description: 'Acompanhe o seu carro de qualquer lugar',
  id: '/c/',
  start_url: '/c/',
  scope: '/c/',
  display: 'standalone',
  orientation: 'portrait',
  background_color: '#0A0C10',
  theme_color: '#0A0C10',
  lang: 'pt-BR',
  icons: [
    {src:'/c/icon-192.png', sizes:'192x192', type:'image/png', purpose:'any'},
    {src:'/c/icon-512.png', sizes:'512x512', type:'image/png', purpose:'any'}
  ]
};

// Service worker: só guarda a "casca" (página + ícones) pra abrir rápido; a API sempre vai na rede.
const SW_JS = `
const V = 'ubyd-c-21';
const SHELL = ['/c/', '/c/manifest.webmanifest', '/c/icon-192.png', '/c/icon-512.png', '/c/apple-touch-icon.png'];
self.addEventListener('install', e => { e.waitUntil(caches.open(V).then(c => c.addAll(SHELL)).then(() => self.skipWaiting())); });
self.addEventListener('activate', e => { e.waitUntil(caches.keys().then(ks => Promise.all(ks.filter(k => k !== V).map(k => caches.delete(k)))).then(() => self.clients.claim())); });
self.addEventListener('push', e => {
  e.waitUntil(self.registration.pushManager.getSubscription().then(s => s ? fetch('/c/api/push-pending', {method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({endpoint: s.endpoint})}).then(r => r.json()) : {msgs: []})
    .catch(() => ({msgs: []}))
    .then(d => { const ms = (d && d.msgs) || []; if(!ms.length) ms.push({title: 'Upgrade Lab', body: 'Novo aviso do seu carro. Toque para abrir.', tag: 'ubyd'});
      return Promise.all(ms.map(m => self.registration.showNotification(m.title, {body: m.body, tag: m.tag + '-' + (m.ts || Date.now()), icon: '/c/icon-192.png', badge: '/c/icon-192.png', data: {url: '/c/'}}))); }));
});
self.addEventListener('notificationclick', e => {
  e.notification.close();
  e.waitUntil(self.clients.matchAll({type: 'window', includeUncontrolled: true}).then(ws => { for(const w of ws){ if('focus' in w) return w.focus(); } return self.clients.openWindow('/c/'); }));
});
self.addEventListener('fetch', e => {
  const u = new URL(e.request.url);
  if (e.request.method !== 'GET' || u.pathname.indexOf('/c/api/') === 0 || u.pathname.indexOf('/c/rec/') === 0) return;   // v244: vídeo/download direto da rede
  // rede primeiro (pega atualização na hora), cache se estiver sem internet
  e.respondWith(fetch(e.request).then(r => { const cp = r.clone(); caches.open(V).then(c => c.put(e.request, cp)); return r; }).catch(() => caches.match(e.request)));
});
`;

const CLIENT_HTML = `<!doctype html>
<html lang="pt-BR"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover,user-scalable=no">
<title>Upgrade Lab</title>
<meta name="theme-color" content="#0A0C10">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="apple-mobile-web-app-title" content="Upgrade Lab">
<link rel="manifest" href="/c/manifest.webmanifest">
<link rel="apple-touch-icon" href="/c/apple-touch-icon.png">
<link rel="icon" type="image/png" href="/c/icon-192.png">
<style>
:root{--bg:#0A0C10;--s1:#141922;--s2:#1A2029;--bd:#232B38;--tx:#E8ECF3;--mu:#8793A6;--fa:#5d687a;--ac:#2BB0A6;--gr:#27C08A;--rd:#EF5350;--am:#F2C25B}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html,body{margin:0;background:var(--bg);color:var(--tx);font:15px/1.45 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;min-height:100%}
body{padding:calc(env(safe-area-inset-top) + 18px) 18px calc(env(safe-area-inset-bottom) + 24px)}
.wrap{max-width:460px;margin:0 auto}
.brand{display:flex;align-items:center;gap:12px;margin:6px 0 22px}
.brand img{width:44px;height:44px;border-radius:12px;background:#fff}
.brand b{font-size:18px;display:block}.brand span{font-size:12.5px;color:var(--mu)}
.card{background:var(--s1);border:1px solid var(--bd);border-radius:16px;padding:18px;margin-bottom:14px}
h2{font-size:19px;margin:0 0 4px}.sub{color:var(--mu);font-size:13.5px;margin:0 0 16px}
label{display:block;font-size:12.5px;color:var(--mu);margin:12px 0 5px}
input[type=text],input[type=password],input[type=email]{width:100%;background:var(--s2);border:1px solid var(--bd);border-radius:11px;color:var(--tx);font-size:16px;padding:13px 14px;outline:none}
input:focus{border-color:var(--ac)}
.code{text-transform:uppercase;letter-spacing:3px;font-family:ui-monospace,Menlo,monospace;font-weight:700;text-align:center;font-size:20px!important}
.btn{display:block;width:100%;border:0;border-radius:12px;padding:14px;font-size:15.5px;font-weight:650;cursor:pointer;margin-top:16px}
.btn-p{background:var(--ac);color:#04201D}.btn-g{background:var(--s2);color:var(--tx);border:1px solid var(--bd)}
.btn:disabled{opacity:.5}
.link{background:none;border:0;color:var(--ac);font-size:14px;padding:12px 0 0;cursor:pointer;width:100%}
.err{color:var(--rd);font-size:13px;min-height:18px;margin-top:10px}
.chk{display:flex;gap:10px;align-items:flex-start;font-size:13px;color:var(--mu);margin-top:14px}
.chk input{margin-top:3px;width:18px;height:18px;accent-color:var(--ac)}
.car{display:flex;align-items:center;gap:14px}
.car .ic{width:46px;height:46px;border-radius:12px;background:var(--s2);display:flex;align-items:center;justify-content:center;font-size:22px}
.car b{font-size:16px}.dot{font-size:12.5px;color:var(--mu)}
.live{margin-top:14px;background:#000;border-radius:12px;aspect-ratio:16/9;position:relative;overflow:hidden}
.live video{width:100%;height:100%;object-fit:contain;display:block;background:#000}
.live.fs{position:fixed;inset:0;z-index:60;width:100vw;height:100vh;height:100dvh;aspect-ratio:auto;margin:0;border-radius:0}
.live canvas{position:absolute;inset:0;width:100%;height:100%;object-fit:contain;background:#000;display:none}
.fsbar{display:none;position:absolute;left:0;right:0;top:0;z-index:4;gap:6px;flex-wrap:wrap;align-items:center;padding:calc(env(safe-area-inset-top) + 8px) 10px 10px;background:linear-gradient(rgba(0,0,0,.75),rgba(0,0,0,0))}
.live.fs .fsbar{display:flex}
.fsx{margin-left:auto;background:rgba(0,0,0,.6);border:1px solid #444;color:#fff;border-radius:99px;padding:6px 12px;font-size:14px}
.fsbtn{position:absolute;right:8px;bottom:8px;z-index:3;background:rgba(0,0,0,.55);border:1px solid #444;color:#fff;border-radius:8px;padding:5px 9px;font-size:13px}
.live.fs .fsbtn{display:none}
.recx{margin-top:18px;border:1px solid var(--bd);border-radius:14px;padding:14px;background:linear-gradient(180deg,var(--s2),transparent)}.recx-hd{display:flex;justify-content:space-between;align-items:flex-start;gap:10px;margin-bottom:12px}.recx-tt{font-size:15px;font-weight:700}.recx-sub,.recx-mu{font-size:12px;color:var(--mu)}.recx-pill{font-size:11.5px;padding:4px 10px;border-radius:999px;border:1px solid var(--bd);color:var(--mu);white-space:nowrap}.recx-pill.rec{color:#ff6b6b;border-color:#ff6b6b55}.recx-pill.rec:before{content:'';display:inline-block;width:7px;height:7px;border-radius:50%;background:#ff4d4d;margin-right:6px;animation:recpulse 1.2s infinite}@keyframes recpulse{50%{opacity:.25}}.recx-tabs{display:flex;gap:4px;background:var(--s2);border:1px solid var(--bd);border-radius:10px;padding:3px;margin-bottom:12px}.recx-tabs button{flex:1;border:0;background:transparent;color:var(--mu);padding:8px;border-radius:8px;font-size:13px;cursor:pointer}.recx-tabs button.on{background:var(--ac);color:#04201D;font-weight:700}.recx-row{display:flex;justify-content:space-between;align-items:center;gap:10px;background:var(--s2);border:1px solid var(--bd);border-radius:10px;padding:11px 12px;font-size:13px}.recx-sw{width:20px;height:20px;flex:0 0 auto}.recx-adj{margin-top:10px;border:1px solid var(--bd);border-radius:10px;padding:10px 12px}.recx-adj summary{cursor:pointer;font-size:13px;color:var(--tx)}.recx-lh{display:flex;justify-content:space-between;align-items:center;margin:14px 0 8px}.recx-lh button{color:var(--ac);font-size:12.5px;background:none;border:none;cursor:pointer}.recx-day{margin:12px 0 6px;font-size:12px;font-weight:700;color:var(--tx);text-transform:capitalize}.recx-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:8px}.recx-card{border:1px solid var(--bd);border-radius:10px;overflow:hidden;background:var(--s2)}.recx-th{position:relative;aspect-ratio:16/9;background:#0b0f14;display:flex;align-items:center;justify-content:center;color:var(--mu);font-size:20px;cursor:pointer}.recx-th img{width:100%;height:100%;object-fit:cover;display:block}.recx-th .play{position:absolute;width:34px;height:34px;border-radius:50%;background:rgba(0,0,0,.55);display:flex;align-items:center;justify-content:center;color:#fff;font-size:14px}.recx-meta{display:flex;align-items:center;justify-content:space-between;padding:7px 8px;font-size:12px}.recx-dl{display:inline-flex;align-items:center;justify-content:center;width:30px;height:28px;border-radius:8px;border:1px solid var(--bd);background:transparent;color:var(--tx);cursor:pointer}.recx-empty{text-align:center;padding:22px 10px;border:1px dashed var(--bd);border-radius:12px}
.ov{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;text-align:center;padding:16px;color:#c9d1dc;font-size:13.5px;background:rgba(0,0,0,.6)}
.on{color:var(--gr)}.off{color:var(--fa)}
.ctl{margin-top:12px;border-top:1px solid rgba(128,128,128,.2);padding-top:10px}.ctlh{font-weight:700;margin-bottom:8px}.cg{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin:8px 0}
.cb{border:1px solid rgba(128,128,128,.35);background:rgba(128,128,128,.08);color:inherit;border-radius:12px;padding:11px 8px;font-size:14px;cursor:pointer}.cb:active{transform:scale(.97)}.cb.cp{background:#2bb0a6;border-color:#2bb0a6;color:#04201d;font-weight:700}
.cb.mic{width:100%;margin:10px 0 2px}.cb.mic.on,.fsx.on{background:#ef5350;border-color:#ef5350;color:#fff}
.cr{display:flex;justify-content:space-between;align-items:center;margin:8px 0}.st{display:flex;align-items:center;gap:10px}.st .cb{width:42px;padding:8px 0;font-size:18px}.st b{min-width:54px;text-align:center}
.chips{display:flex;gap:6px;flex-wrap:wrap;margin-top:8px}.chip{background:var(--s2);border:1px solid var(--bd);color:var(--tx);border-radius:99px;padding:6px 12px;font-size:13px}.chip.sel{background:var(--ac);color:#04201D;border-color:var(--ac);font-weight:700}
select{background:var(--s2);color:var(--tx);border:1px solid var(--bd);border-radius:10px;padding:6px 8px;font-size:13px}
.tag{display:inline-block;font-size:11px;font-weight:700;padding:2px 8px;border-radius:99px;background:var(--s2);border:1px solid var(--bd);color:var(--mu)}
.hint{background:#10251f;border:1px solid #1f4d43;color:#bfe9e3;border-radius:14px;padding:14px;font-size:13.5px;margin-bottom:14px;position:relative}
.hint b{color:#fff}.hint .x{position:absolute;top:6px;right:10px;background:none;border:0;color:#8fbfb8;font-size:20px}
.small{font-size:12px;color:var(--fa);margin-top:16px;text-align:center}
.hide{display:none}
.tbar{display:flex;gap:4px;background:var(--s2);border:1px solid var(--bd);border-radius:12px;padding:3px;margin:14px 0 12px}
.tbar b{flex:1;text-align:center;font-size:12px;font-weight:600;color:var(--mu);padding:9px 2px;border-radius:9px;cursor:pointer}
.tbar b.on{background:var(--ac);color:#04201D}
.mrow{display:flex;gap:8px;margin-top:10px}
.mcard{flex:1;background:var(--s2);border:1px solid var(--bd);border-radius:12px;padding:10px 6px;text-align:center}
.mcard .l{font-size:10px;text-transform:uppercase;letter-spacing:.04em;color:var(--mu)}
.mcard .v{font-size:16px;font-weight:700;margin-top:3px}
.ringbox{display:flex;flex-direction:column;align-items:center;margin:4px 0 2px}
.ring{width:148px;height:148px;border-radius:50%;display:flex;align-items:center;justify-content:center;position:relative}
.ring .in{position:absolute;inset:13px;border-radius:50%;background:var(--s1);display:flex;flex-direction:column;align-items:center;justify-content:center}
.trow2{display:flex;justify-content:space-between;align-items:center;padding:11px 0;border-bottom:1px solid var(--bd)}
.trow2:last-child{border-bottom:0}
.zer{background:transparent;border:1px solid var(--ac);color:var(--ac);border-radius:99px;font-size:11px;font-weight:600;padding:5px 11px;margin-left:10px}
.entry{display:flex;align-items:center;gap:12px;background:var(--s2);border:1px solid var(--bd);border-radius:12px;padding:12px;margin-top:10px;width:100%;text-align:left;color:var(--tx);cursor:pointer}
.entry .ei{width:38px;height:38px;border-radius:11px;background:rgba(43,176,166,.14);color:var(--ac);display:flex;align-items:center;justify-content:center;font-size:18px;flex:none}
.sect{font-size:10px;letter-spacing:.06em;text-transform:uppercase;color:var(--mu);margin:16px 0 2px}
</style></head><body><div class="wrap">
<div class="brand"><img src="/c/icon-192.png" alt=""><div><b>Upgrade Lab</b><span>O seu carro, de qualquer lugar</span></div></div>

<div id="install" class="hint hide"><button class="x" onclick="hideInstall()">×</button><span id="install-txt"></span></div>

<!-- LOGIN -->
<div id="v-login" class="card hide">
  <h2>Entrar</h2><p class="sub">Use o login criado quando você vinculou o carro.</p>
  <form onsubmit="return doLogin(event)">
    <label>E-mail</label><input id="lu" type="email" autocomplete="username" autocapitalize="none" spellcheck="false">
    <label>Senha</label><input id="lp" type="password" autocomplete="current-password">
    <button class="btn btn-p" id="lb">Entrar</button>
  </form>
  <div class="err" id="le"></div>
  <button class="link" onclick="show('pair')">Primeiro acesso? Vincular meu carro</button>
  <button class="link" style="color:var(--mu);padding-top:6px" onclick="startForgot()">Esqueci minha senha</button>
</div>

<!-- ESQUECI A SENHA -->
<div id="v-forgot" class="card hide">
  <h2>Nova senha</h2>
  <div id="fg1"><p class="sub">Digite o seu e-mail (o mesmo do seu login). Enviaremos um código de 6 dígitos para ele.</p>
    <label>E-mail</label><input id="fu" type="email" autocomplete="username" autocapitalize="none" spellcheck="false">
    <button class="btn btn-p" id="fb1" onclick="fgRequest()">Enviar código</button></div>
  <div id="fg2" class="hide"><p class="sub">Enviamos um <b>código de 6 dígitos</b> para o seu e-mail. Digite-o abaixo (confira também o spam).</p>
    <label>Código</label><input id="fc" class="code" type="text" inputmode="numeric" maxlength="6" placeholder="000000">
    <button class="btn btn-p" id="fb2" onclick="fgVerify()">Confirmar código</button></div>
  <div id="fg3" class="hide"><p class="sub">Código confirmado. Crie a sua senha nova.</p>
    <label>Nova senha (mín. 8 caracteres)</label><input id="fp1" type="password" autocomplete="new-password">
    <label>Confirme a senha</label><input id="fp2" type="password" autocomplete="new-password">
    <button class="btn btn-p" id="fb3" onclick="fgSet()">Salvar senha nova</button></div>
  <div class="err" id="fe"></div>
  <button class="link" onclick="show('login')">Voltar para o login</button>
</div>

<!-- VINCULAR -->
<div id="v-pair" class="card hide">
  <button class="link hide" id="pback" style="margin:0 0 6px;padding:0" onclick="show('home')">‹ Voltar</button>
  <h2>Vincular meu carro</h2><p class="sub">Digite o código que a Upgrade Lab te passou e crie o seu login.</p>
  <form onsubmit="return doPair(event)">
    <label>Código de vínculo</label><input id="pc" class="code" type="text" maxlength="9" placeholder="XXXX-XXXX" autocapitalize="characters" spellcheck="false" oninput="fmtCode(this)">
    <label>Seu e-mail (será o seu login)</label><input id="pu" type="email" autocomplete="username" autocapitalize="none" spellcheck="false">
    <label>Crie uma senha (mín. 8 caracteres)</label><input id="pp" type="password" autocomplete="new-password">
    <div class="chk"><input id="pk" type="checkbox"><span>Sou o responsável pelo veículo e autorizo a exibição das câmeras dele neste app. As imagens são transmitidas ao vivo, só quando eu abrir o app, e não são gravadas pela Upgrade Lab.</span></div>
    <button class="btn btn-p" id="pb">Vincular</button>
  </form>
  <div class="err" id="pe"></div>
  <p class="small">Já tem login e quer adicionar outro carro? Use o mesmo usuário e senha.</p>
  <button class="link" id="phave" onclick="show('login')">Já tenho login</button>
</div>

<!-- HOME -->
<div id="v-home" class="hide">
  <div class="card hide" id="pushcard" style="display:flex;align-items:center;gap:12px"><div style="flex:1"><b>🔔 Avisos no celular</b><div class="dot" id="pushtxt">Receba aviso de bateria 12V baixa e do modo guardião.</div></div><button class="btn btn-p" style="width:auto;padding:10px 14px;margin:0" id="pushbtn" onclick="enablePush()">Ativar</button></div>
  <div id="cars"></div>
  <button class="btn btn-g" onclick="show('pair')">+ Vincular outro carro</button>
  <button class="link" onclick="logout()">Sair</button>
  <p class="small" id="who"></p>
</div>
</div>
<style>.advi{display:flex;align-items:center;gap:12px;padding:13px 4px;border-bottom:1px solid var(--bd);font-size:14px;cursor:pointer}.advi span{font-size:18px;width:24px;text-align:center}</style>
<script>
var T=null,U=null,CARS=[];var DIAG=/[?&]diag=1/.test(location.search);try{T=localStorage.getItem('ubyd_c_token');U=localStorage.getItem('ubyd_c_user');}catch(e){}
function $(i){return document.getElementById(i);}
function esc(s){return String(s==null?'':s).replace(/[&<>"']/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c];});}
function show(v){['login','pair','home','forgot'].forEach(function(x){$('v-'+x).classList.toggle('hide',x!==v);});
 if(v==='pair'){var logado=!!T;$('pback').classList.toggle('hide',!logado);$('phave').classList.toggle('hide',logado);if(logado&&U&&!$('pu').value)$('pu').value=U;}if(v==='home'){loadMe();pushState();startHomePoll();}else{stopHomePoll();}}
function save(t,u){T=t;U=u;try{localStorage.setItem('ubyd_c_token',t);localStorage.setItem('ubyd_c_user',u);}catch(e){}}
function logout(){T=null;U=null;try{localStorage.removeItem('ubyd_c_token');localStorage.removeItem('ubyd_c_user');}catch(e){}show('login');}
function api(path,body){return fetch(path,{method:body?'POST':'GET',headers:Object.assign({'Content-Type':'application/json'},T?{'Authorization':'Bearer '+T}:{}),body:body?JSON.stringify(body):undefined})
 .then(function(r){return r.json().catch(function(){return {};}).then(function(j){if(r.status===401&&T&&path.indexOf('/login')<0&&path.indexOf('/pair')<0){logout();}if(!r.ok)throw new Error(j.error||'Falha de conexão');return j;});});}
function fmtCode(el){var v=el.value.toUpperCase().replace(/[^A-Z0-9]/g,'').slice(0,8);el.value=v.length>4?v.slice(0,4)+'-'+v.slice(4):v;}
function busy(b,on,txt){b.disabled=on;b.textContent=txt;}
function doLogin(e){e.preventDefault();var b=$('lb');$('le').textContent='';busy(b,true,'Entrando…');
 api('/c/api/login',{user:$('lu').value,pass:$('lp').value}).then(function(r){save(r.token,r.user);$('lp').value='';show('home');})
 .catch(function(x){$('le').textContent=x.message;}).then(function(){busy(b,false,'Entrar');});return false;}
function doPair(e){e.preventDefault();var b=$('pb');$('pe').textContent='';
 if(!$('pk').checked){$('pe').textContent='Marque a autorização para continuar.';return false;}
 busy(b,true,'Vinculando…');
 api('/c/api/pair',{code:$('pc').value,user:$('pu').value,pass:$('pp').value,consent:true}).then(function(r){save(r.token,r.user);$('pp').value='';$('pc').value='';show('home');})
 .catch(function(x){$('pe').textContent=x.message;}).then(function(){busy(b,false,'Vincular');});return false;}
function ago(ms){if(!ms)return 'sem registro';var m=Math.round((Date.now()-ms)/60000);if(m<2)return 'agora há pouco';if(m<60)return 'há '+m+' min';var h=Math.round(m/60);if(h<24)return 'há '+h+' h';return 'há '+Math.round(h/24)+' dia(s)';}
function loadMe(){if(LIVE)stopLive();$('cars').innerHTML='<div class="card" style="color:var(--mu)">Carregando…</div>';$('who').textContent=U?('Conectado como '+U):'';
 api('/c/api/me').then(function(r){
  if(!r.cars.length){$('cars').innerHTML='<div class="card"><h2>Nenhum carro vinculado</h2><p class="sub" style="margin:0">Peça um código de vínculo à Upgrade Lab e toque em "Vincular outro carro".</p></div>';return;}
  CARS=r.cars;$('cars').innerHTML=r.cars.map(function(c,i){
   var st=!c.active?'<span class="tag" style="color:var(--am)">Acesso suspenso</span>':(!(c.monitor||c.controls)?'<span class="tag">Monitoramento desligado</span>':'<span class="tag" style="color:var(--gr)">'+(c.monitor&&c.controls?'Câmeras e controles liberados':c.monitor?'Câmeras liberadas':'Controles liberados')+'</span>');
   var conn=c.online?'<span class="on">● Online agora</span>':'<span class="off">○ Desligado ou sem internet · último contato '+ago(c.seen)+'</span>';
   var can=c.active&&c.monitor,cc=c.active&&c.controls;
   var camBlock = can?('<div class="live" id="live-'+i+'"><video id="vid-'+i+'" playsinline muted autoplay onclick="openFull('+i+')"></video><canvas id="cv-'+i+'" onclick="openFull('+i+')"></canvas><div class="fsbar" id="fsb-'+i+'"></div><button class="fsbtn" onclick="openFull('+i+')">⛶</button><button class="fsbtn" id="rotb-'+i+'" title="Girar / espelhar esta câmera" style="right:52px;display:none" onclick="event.stopPropagation();camRotNext('+i+')">⟳</button><div class="ov" id="ov-'+i+'">📷 Toque em “Ver ao vivo”</div></div>'+
      '<div class="dot" id="inf-'+i+'" style="margin-top:6px;min-height:16px"></div>'+
      (DIAG?'<div class="dot" id="sta-'+i+'" style="min-height:16px"></div>':'')+
      '<div class="chips" id="cams-'+i+'"></div>'+
      '<button class="cb mic" id="mic-'+i+'" onclick="toggleMic('+i+')">🎤 Ouvir o carro</button>'+
      (DIAG?'<div class="dot" style="margin-top:8px">Resolução (teste): <select id="sz-'+i+'" onchange="pickCam('+i+',null)"><option value="auto">Padrão (720x576)</option><option>1280x720</option><option>1920x1080</option><option>1280x960</option><option>720x576</option><option>720x480</option><option>5120x960</option></select> Codec: <select id="cd-'+i+'" onchange="restartLive('+i+')"><option value="auto">H264 (padrão)</option><option>VP8</option></select></div>':'')+
      '<button class="btn btn-p" id="pb-'+i+'" onclick="toggleLive('+i+')">▶ Ver ao vivo</button>'+
      // v228: seção de Gravações redesenhada (abas Carro ligado / Sentinela, ajustes recolhíveis, clipes em cartões)
      '<div id="rec-'+i+'" class="recx">'+
        '<div class="recx-hd"><div><div class="recx-tt">Gravações</div><div class="recx-sub">Dashcam do seu carro, guardada na memória da central</div></div><span class="recx-pill" id="recst-'+i+'">—</span></div>'+
        '<div class="recx-tabs" id="rectabs-'+i+'"><button type="button" class="on" onclick="recTab('+i+',0)">Carro ligado</button><button type="button" onclick="recTab('+i+',1)">Sentinela</button></div>'+
        '<div id="recpane0-'+i+'">'+
          '<label class="recx-row"><span><b>Gravar com o carro ligado</b><br><span class="recx-mu" id="recsegtxt-'+i+'">Contínuo, em clipes de 1 minuto</span></span><input type="checkbox" id="recon-'+i+'" onchange="recToggle('+i+',this.checked)" class="recx-sw"></label>'+
          '<label class="recx-row"><span><b>Gravar o áudio da cabine</b><br><span class="recx-mu">Som do microfone do carro junto com o vídeo</span></span><input type="checkbox" id="recaud-'+i+'" onchange="recAud('+i+',this.checked)" class="recx-sw" checked></label>'+
          '<details class="recx-adj"><summary>Ajustes da gravação</summary>'+
            '<div class="recx-mu" style="margin:10px 0 6px">Qualidade</div>'+
            '<div id="recq-'+i+'" style="display:flex;gap:5px"><button type="button" onclick="recQ('+i+',0)">Econômica</button><button type="button" onclick="recQ('+i+',1)">Alta</button><button type="button" onclick="recQ('+i+',2)">Máxima</button></div>'+
            '<div style="display:flex;justify-content:space-between;align-items:center;margin:14px 0 6px" class="recx-mu"><span>Duração de cada clipe</span>'+
             '<select id="recseg-'+i+'" onchange="recSeg('+i+',this.value)" style="background:var(--s2);color:var(--tx);border:1px solid var(--bd);border-radius:8px;padding:6px 8px">'+
             [1,2,3,4,5,6,7,8,9,10].map(function(n){return '<option value="'+n+'">'+n+' min</option>';}).join('')+'</select></div>'+
            '<div style="display:flex;justify-content:space-between;margin:14px 0 6px" class="recx-mu"><span>Espaço reservado no carro</span><span id="recgbv-'+i+'">16 GB</span></div>'+
            '<input type="range" min="2" max="128" step="2" value="16" id="recgb-'+i+'" style="width:100%" oninput="recGbLbl('+i+',this.value)" onchange="recGb('+i+',this.value)">'+
            '<div class="mut" id="recgbmax-'+i+'" style="font-size:11px;margin-top:2px"></div>'+
            '<div id="recest-'+i+'" style="font-size:12px;color:var(--ac);margin-top:8px;font-weight:600">—</div>'+
            '<div class="recx-mu" style="margin-top:8px;line-height:1.5">Ao encher, apaga o clipe mais antigo. Assistir não gasta a memória do carro; baixar salva no seu aparelho.</div>'+
          '</details>'+
          '<div id="recmsg-'+i+'" style="min-height:14px;margin-top:6px;font-size:12.5px"></div>'+
        '</div>'+
        '<div id="recpane1-'+i+'" style="display:none">'+
          '<label class="recx-row"><span><b>Sentinela</b><br><span class="recx-mu">Com o carro desligado, grava sozinho quando algo se mexe perto dele e avisa no seu celular</span></span><input type="checkbox" id="senton-'+i+'" onchange="sentToggle('+i+',this.checked)" class="recx-sw"></label>'+
          '<div class="recx-mu" style="margin:10px 0 6px">Sensibilidade</div>'+
          '<div id="sents-'+i+'" style="display:flex;gap:5px"><button type="button" onclick="sentSens('+i+',0)">Baixa</button><button type="button" onclick="sentSens('+i+',1)">Média</button><button type="button" onclick="sentSens('+i+',2)">Alta</button></div>'+
          '<div class="recx-mu" style="margin-top:8px;line-height:1.5">Usa as câmeras do carro com ele desligado: gasta a bateria 12V. Desliga sozinho se a 12V ficar baixa. Cada movimento vira um clipe de 15 s a 2 min.</div>'+
          '<div id="sentmsg-'+i+'" style="min-height:14px;margin-top:6px;font-size:12.5px"></div>'+
        '</div>'+
          '<div class="recx-lh"><b>Clipes gravados</b><button type="button" onclick="recLoadList('+i+')">↻ Atualizar</button></div>'+
          '<div id="reclist-'+i+'" class="recx-mu">Toque em “Atualizar” para carregar as gravações do carro.</div>'+
      '</div>')
     :'<div class="live"><div class="ov">📷 As câmeras não estão liberadas para este carro.</div></div>';

   var painel = (c.bat?teleAlert(c.bat,c.bat.vig):'')+
    '<div class="ringbox"><div id="st-'+i+'" style="font-size:12px;font-weight:600;margin-bottom:8px;min-height:16px"></div><div class="ring" id="ring-'+i+'"><div class="in"><div style="font-size:30px;font-weight:700" id="soc-'+i+'">—</div><div style="font-size:10px;letter-spacing:2px;color:var(--mu)">BATERIA</div><div style="font-size:12px;color:#e0a640;font-weight:600" id="gas-'+i+'"></div><div style="font-size:12px;color:var(--gr);font-weight:600;margin-top:7px" id="soh-'+i+'"></div></div></div></div>'+
    '<div style="display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px">'+
     '<div class="mcard" style="text-align:center"><div class="l" style="line-height:1.3">Autonomia estimada pelo carro</div><div class="v" style="color:var(--mu);margin-top:6px" id="rngc-'+i+'">—</div></div>'+
     '<div class="mcard" style="text-align:center;border:1.5px solid var(--ac)"><div class="l" style="line-height:1.3">Autonomia real pelo seu consumo</div><div class="v" style="color:var(--ac);margin-top:6px" id="rng-'+i+'">—</div></div></div>'+
    '<div class="mcard" style="text-align:left;margin-top:10px;padding:12px 14px;font-size:12px;line-height:1.5;color:var(--mu)">'+
     '<div><b style="color:var(--tx);font-weight:600">Estimada pelo carro:</b> número que o próprio carro mostra no painel. Usa uma média de fábrica e costuma ser otimista.</div>'+
     '<div style="margin-top:6px"><b style="color:var(--ac);font-weight:600">Real:</b> calculada com o seu jeito de dirigir nos últimos 50 km rodados.</div>'+
     '<div style="margin-top:6px" id="rngs-'+i+'"></div></div>'+
    '<div id="map-'+i+'" style="margin-top:12px;width:100%;aspect-ratio:1/1;background:var(--s1);border:1px solid var(--bd);border-radius:14px;overflow:hidden;position:relative"><div id="mapph-'+i+'" style="position:absolute;inset:0;display:flex;align-items:center;justify-content:center;color:var(--mu);font-size:12.5px;text-align:center;padding:16px">Localização em tempo real aparece aqui quando o carro estiver com GPS.</div></div>'+
    '<div class="card" style="padding:3px 14px;margin:12px 0 0"><div class="trow2"><span class="mu" style="color:var(--mu)">Odômetro</span><b id="odo-'+i+'">—</b></div>'+
      '<div class="trow2" id="otr-'+i+'" style="display:none"><span style="color:var(--mu)">Temperatura externa</span><b id="ot-'+i+'">—</b></div>'+
      '<div class="trow2" id="vdr-'+i+'" style="display:none"><span style="color:var(--mu)">Vidros</span><b id="vd-'+i+'">—</b></div>'+
      '<div class="trow2" id="pnr-'+i+'" style="display:none"><span style="color:var(--mu)">Pneus (psi)</span><b id="pn-'+i+'" style="text-align:right;line-height:1.35">—</b></div>'+
      '<div class="trow2"><span style="color:var(--mu)">Trip A</span><span style="display:flex;align-items:center"><b id="ta-'+i+'">—</b><button class="zer" onclick="tripDetails('+i+',\\'a\\')">detalhes</button><button class="zer" onclick="tripReset('+i+',\\'a\\')">zerar</button></span></div>'+
      '<div class="trow2"><span style="color:var(--mu)">Trip B</span><span style="display:flex;align-items:center"><b id="tb2-'+i+'">—</b><button class="zer" onclick="tripDetails('+i+',\\'b\\')">detalhes</button><button class="zer" onclick="tripReset('+i+',\\'b\\')">zerar</button></span></div></div>'+
    '<div class="sect">Consumo e histórico</div><div id="bat-'+i+'" style="margin-top:4px"></div>';

   var ctl = (cc?ctlPanel(i):'<div style="color:var(--mu);font-size:13px;padding:8px 0">Os controles não estão liberados para este carro.</div>')+
    (cc?('<div class="sect">Personalização</div><button class="entry" onclick="openWall('+i+')"><div class="ei">🖼</div><div style="flex:1"><b>Papel de parede</b><div style="font-size:11.5px;color:var(--mu)">Trocar a tela inicial do carro</div></div><span style="color:var(--fa)">›</span></button>'):'');

   var rev = '<div class="card" style="margin:0"><div style="display:flex;align-items:center;gap:10px;margin-bottom:10px"><div class="ei" style="background:var(--s2);color:var(--ac)">🔧</div><b style="font-size:16px">Modo revisão</b></div>'+
    '<p style="color:var(--tx);font-size:13px;line-height:1.5;margin:0 0 9px;font-weight:500">Vai deixar o carro com um terceiro ou levar o veículo para revisão? Não quer ninguém abrindo os seus aplicativos e configurações?</p>'+
    '<p style="color:var(--mu);font-size:12.5px;line-height:1.5;margin:0 0 14px">O modo revisão recolhe o Upgrade Lab e tudo que você instalou e repõe o papel de parede original da BYD. Seus apps e ajustes ficam guardados, nada é apagado — pegue o carro de volta e seus apps e configurações reaparecem como estavam.</p>'+
    '<div id="revst-'+i+'"></div>'+
    '<button class="btn" style="background:var(--am);color:#3a2a06;margin-top:4px" onclick="enterReview('+i+')">Entrar no modo revisão</button>'+
    '<button class="btn btn-g" onclick="exitReview('+i+')">Sair do modo revisão agora</button>'+
    '<div style="color:var(--fa);font-size:11px;margin-top:8px;text-align:center">Você sai na hora por aqui, sem esperar a data.</div>'+
    '</div>'+
    '<div class="card" style="margin:10px 0 0;display:flex;align-items:center;gap:12px;cursor:pointer" onclick="openAdv('+i+')"><div class="ei" style="background:var(--s2);color:var(--ac)">⚙️</div><div style="flex:1"><b style="font-size:15px">Serviços avançados</b><div style="color:var(--mu);font-size:12.5px">Reiniciar e reparar funções do app</div></div><span style="color:var(--mu);font-size:18px">›</span></div>';
   rev = '<div id="revm-'+i+'">'+rev+'</div><div id="reva-'+i+'" class="hide">'+
    '<div class="card" style="margin:0"><div style="display:flex;align-items:center;gap:10px;margin-bottom:6px"><button class="link" style="margin:0;padding:0 6px 0 0" onclick="closeAdv('+i+')">‹ Voltar</button><b style="font-size:16px">Serviços avançados</b></div>'+
    '<div id="advst-'+i+'"></div><div id="locfst-'+i+'"></div><div id="prepst-'+i+'"></div>'+
    '<div class="advi" onclick="advCmd('+i+',\\'reboot_unit\\')"><span>🔁</span>Reiniciar central</div>'+
    '<div class="advi" onclick="advCmd('+i+',\\'mic_reset\\')"><span>🎙</span>Reiniciar microfone</div>'+
    '<div class="advi" onclick="fixLoc('+i+')"><span>📍</span>Reiniciar localização</div>'+
    '<div class="advi" onclick="repairPerms('+i+')"><span>🛡</span>Reiniciar permissões dos apps</div>'+
    '<div class="advi" onclick="openConsumo('+i+')"><span>📊</span>Consumo do veículo (tempo real)</div>'+
    '<div class="advi" style="border:none" onclick="remoteInfo('+i+')"><span>📲</span>Acesso remoto (suporte Upgrade Lab)</div>'+
    '<div id="rcode-'+i+'"></div><div id="consumo-'+i+'" style="margin-top:8px"></div></div></div>';

   return '<div class="card"><div class="car"><div class="ic">🚗</div><div style="flex:1"><b>'+esc(c.nome)+'</b><div class="dot" id="conn-'+i+'">'+conn+'</div></div></div>'+
    '<div style="margin-top:10px">'+st+'</div>'+
    '<div class="tbar" id="tb-'+i+'"><b class="on" onclick="tab('+i+',\\'pa\\')">Painel</b><b onclick="tab('+i+',\\'cam\\')">Câmeras</b><b onclick="tab('+i+',\\'ct\\')">Controles</b><b onclick="tab('+i+',\\'pc\\')">Percursos</b><b onclick="tab('+i+',\\'rv\\')">Revisão</b></div>'+
    '<div class="pane" id="pn-'+i+'-pa">'+painel+'</div>'+
    '<div class="pane hide" id="pn-'+i+'-cam">'+camBlock+'</div>'+
    '<div class="pane hide" id="pn-'+i+'-ct">'+ctl+'</div>'+
    '<div class="pane hide" id="pn-'+i+'-pc"><div id="trips-'+i+'" style="margin-top:6px"></div><div id="tmap-'+i+'" class="tmap" style="height:0;margin-top:10px;border-radius:12px;overflow:hidden;transition:height .25s"></div><div id="tslider-'+i+'" style="margin-top:8px"></div></div>'+
    '<div class="pane hide" id="pn-'+i+'-rv">'+rev+'</div>'+
    '<button class="link" style="color:var(--fa);font-size:12.5px" onclick="unlink('+i+')">Desvincular este carro</button></div>';
  }).join('');
  for(var q=0;q<CARS.length;q++){fillPainel(q);ensureHist(q);}
 }).catch(function(x){$('cars').innerHTML='<div class="card"><div class="err">'+esc(x.message)+'</div><button class="btn btn-g" onclick="loadMe()">Tentar de novo</button></div>';});}
function unlink(i){var c=CARS[i];if(!c||!confirm('Desvincular '+c.nome+' deste login?'))return;api('/c/api/unlink',{car:c.id}).then(loadMe).catch(function(x){alert(x.message);});}

/* notificações */
function b64uToU8(s){s=s.replace(/-/g,'+').replace(/_/g,'/');while(s.length%4)s+='=';var r=atob(s),a=new Uint8Array(r.length);for(var i=0;i<r.length;i++)a[i]=r.charCodeAt(i);return a;}
function pushState(){var c=$('pushcard');if(!c)return;if(!('serviceWorker' in navigator)||!('PushManager' in window)||!('Notification' in window)){c.classList.add('hide');return;}
 c.classList.remove('hide');
 navigator.serviceWorker.ready.then(function(reg){return reg.pushManager.getSubscription();}).then(function(s){
  if(s&&Notification.permission==='granted'){$('pushtxt').textContent='Ativado neste celular ✓ (12V baixa e modo guardião).';$('pushbtn').textContent='Testar';}
  else if(Notification.permission==='denied'){$('pushtxt').textContent='As notificações estão bloqueadas para este site. Libere nas configurações do navegador.';}
 }).catch(function(){});}
function enablePush(){var b=$('pushbtn');b.disabled=true;
 Notification.requestPermission().then(function(p){if(p!=='granted')throw new Error('Permissão negada');return Promise.all([navigator.serviceWorker.ready,api('/c/api/push-key')]);})
 .then(function(x){return x[0].pushManager.getSubscription().then(function(s){return s||x[0].pushManager.subscribe({userVisibleOnly:true,applicationServerKey:b64uToU8(x[1].key)});});})
 .then(function(sub){return api('/c/api/push-sub',{sub:sub.toJSON()});})
 .then(function(){$('pushtxt').textContent='Ativado neste celular ✓ — mandamos uma notificação de teste.';$('pushbtn').textContent='Testar';})
 .catch(function(e){$('pushtxt').textContent='Não consegui ativar: '+(e&&e.message||e)+(/iPhone|iPad/.test(navigator.userAgent)?' (no iPhone, adicione o app à Tela de Início antes)':'');})
 .then(function(){b.disabled=false;});}

/* controles do carro */
var CTL={};
function acOf(i){var c=CARS[i];return (c&&c.ac)||null;}
/* v134: o valor escolhido vale até o carro CONFIRMAR o mesmo valor (ou 20s). Antes bastavam 3s e a
   leitura antiga do carro sobrescrevia a escolha (ex.: ventilação voltava de 5 para 2). */
function acWant(s,field,val){var w=s.want&&s.want[field];
 if(!w)return true;                         /* sem alvo pendente: aceita o que o carro mandou */
 if(val===w.val){delete s.want[field];return true;} /* carro confirmou o alvo */
 if(Date.now()<w.until)return false;        /* ainda esperando confirmação: mantém o alvo escolhido */
 delete s.want[field];return true;}         /* 20s sem confirmar: desiste e aceita o carro */
function ctlState(i){var s=CTL[i];if(!s){s=CTL[i]={temp:22,fan:3,on:false,touched:0,want:{}};}
 if(!s.want)s.want={};
 var a=acOf(i);if(a){if(a.temp!=null&&acWant(s,'temp',a.temp))s.temp=a.temp;if(a.fan!=null&&acWant(s,'fan',a.fan))s.fan=a.fan;if(a.on!=null&&acWant(s,'on',!!a.on))s.on=!!a.on;}
 return s;}
function ctlPanel(i){var s=ctlState(i);
 var b=function(cmd,n,t,cls){return '<button class="cb'+(cls?' '+cls:'')+'" onclick="ctl('+i+',\\''+cmd+'\\','+(n==null?'null':n)+')">'+t+'</button>';};
 return '<div class="ctl"><div class="ctlh">❄ Ar-condicionado</div>'+
  '<div class="cg">'+
    '<button class="cb'+(s.on?' cp':'')+'" id="ac-on-'+i+'" onclick="ctl('+i+',\\'ac_on\\',null)">🟢 Ligar ar</button>'+
    '<button class="cb'+(!s.on?' cp':'')+'" id="ac-off-'+i+'" onclick="ctl('+i+',\\'ac_off\\',null)">⏹ Desligar ar</button>'+
  '</div>'+
  '<div class="cr"><span>🌡 Temperatura</span><span class="st">'+b('temp',-1,'−')+'<b id="ct-'+i+'">'+s.temp+' °C</b>'+b('temp',1,'+')+'</span></div>'+
  '<div class="cr"><span>🌀 Velocidade</span><span class="st">'+b('fan',-1,'−')+'<b id="cf-'+i+'">'+s.fan+'</b>'+b('fan',1,'+')+'</span></div>'+
  '<div class="ctlh" style="margin-top:14px">🎛 Comandos do veículo</div>'+
  '<div class="cg">'+b('car_on',null,'🚗 Ligar veículo')+b('car_off',null,'⏻ Desligar veículo')+'</div>'+
  '<div class="cg">'+b('lock',null,'🔒 Trancar')+b('unlock',null,'🔓 Destrancar')+'</div>'+
  '<div class="cg">'+b('flash',null,'💡 Piscar')+b('find',null,'📣 Achar o carro')+'</div>'+
  '<div class="cg">'+b('win',1,'⬇ Abrir janelas')+b('win',2,'⬆ Fechar janelas')+'</div>'+
  ((CARS[i]&&CARS[i].bat&&CARS[i].bat.pm===1)?('<div class="ctlh" style="margin-top:14px">🧳 Porta-malas</div>'+
   '<div class="cg">'+b('trunk_open',null,'⬆ Abrir')+b('trunk_close',null,'⬇ Fechar')+'</div>'+
   '<div class="cg">'+b('trunk_stop',null,'⏸ Parar')+'</div>'):'')+
  ((CARS[i]&&CARS[i].bat&&CARS[i].bat.teto!=null)?('<div class="ctlh" style="margin-top:14px">☀ Teto solar <span style="font-weight:500;color:var(--mu)">('+(CARS[i].bat.teto?'aberto':'fechado')+')</span></div>'+
   '<div class="cg">'+b('roof_open',null,'⬅ Abrir teto')+b('roof_close',null,'➡ Fechar teto')+'</div>'):'')+

  '<div class="dot" id="cs-'+i+'" style="min-height:18px;margin-top:6px"></div></div>';}
function applyAc(i,ac){if(!ac)return;var c=CARS[i];if(c)c.ac=ac;var s=CTL[i];if(!s)s=ctlState(i);if(!s.want)s.want={};
 if(ac.temp!=null&&acWant(s,'temp',ac.temp)){s.temp=ac.temp;var e=$('ct-'+i);if(e)e.textContent=ac.temp+' °C';}
 if(ac.fan!=null&&acWant(s,'fan',ac.fan)){s.fan=ac.fan;var f=$('cf-'+i);if(f)f.textContent=ac.fan;}
 if(ac.on!=null&&acWant(s,'on',!!ac.on)){s.on=!!ac.on;var on=$('ac-on-'+i),off=$('ac-off-'+i);if(on)on.classList.toggle('cp',s.on);if(off)off.classList.toggle('cp',!s.on);}}
var CTLN={ac_on:'Ligando o ar',ac_off:'Desligando o ar',car_on:'Ligando o veículo',car_off:'Desligando o veículo',temp:'Ajustando a temperatura',fan:'Ajustando a velocidade',lock:'Trancando',unlock:'Destrancando',flash:'Piscando os faróis',find:'Piscando e buzinando',win:'Movendo as janelas',trunk_open:'Abrindo o porta-malas',trunk_close:'Fechando o porta-malas',trunk_stop:'Parando o porta-malas',roof_open:'Abrindo o teto',roof_close:'Fechando o teto',shade_open:'Abrindo a cortina',shade_close:'Fechando a cortina',mic_reset:'Reiniciando o microfone',reboot_unit:'Reiniciando a central'};
function ctl(i,cmd,n){var c=CARS[i],s=ctlState(i);if(!c)return;var st=$('cs-'+i);s.touched=Date.now();if(!s.want)s.want={};var ALVO=20000;
 if(cmd==='ac_on'||cmd==='ac_off'){s.on=(cmd==='ac_on');s.want.on={val:s.on,until:Date.now()+ALVO};var on=$('ac-on-'+i),off=$('ac-off-'+i);if(on)on.classList.toggle('cp',s.on);if(off)off.classList.toggle('cp',!s.on);}
 if(cmd==='temp'){s.temp=Math.max(17,Math.min(33,s.temp+n));n=s.temp;s.want.temp={val:s.temp,until:Date.now()+ALVO};$('ct-'+i).textContent=n+' °C';}
 if(cmd==='fan'){s.fan=Math.max(1,Math.min(7,s.fan+n));n=s.fan;s.want.fan={val:s.fan,until:Date.now()+ALVO};$('cf-'+i).textContent=n;}
 if(cmd==='win'&&n===1&&!confirm('Abrir as janelas do carro?'))return;
 if(cmd==='roof_open'&&!confirm('Abrir o teto solar?'))return;
 if(cmd==='trunk_open'&&!confirm('Abrir o porta-malas?'))return;
 if(cmd==='reboot_unit'&&!confirm('Reiniciar a central do carro? A tela vai desligar e voltar em ~1 min. Faça só com o carro parado.'))return;
 clearTimeout(s.deb);s.deb=setTimeout(function(){
  st.textContent='⏳ '+CTLN[cmd]+'…';st.style.color='var(--mu)';
  var done=false,ws=new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/c/ws?car='+encodeURIComponent(c.id)+'&t='+encodeURIComponent(T));
  var end=function(t,ok){if(done)return;done=true;clearTimeout(to);st.textContent=t;st.style.color=ok?'var(--gr)':'var(--am)';try{ws.close();}catch(e){}};
  var to=setTimeout(function(){end('✕ O carro não respondeu. Tente de novo.',false);},30000);
  ws.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}
   if(m.t==='hello'){if(!m.online)end('✕ O carro está desligado da internet agora.',false);else ws.send(JSON.stringify({t:'ctl',cmd:cmd,n:n}));}
   else if(m.t==='ctlres')end(m.ok?'✓ Feito':'✕ '+(m.msg||'Não funcionou neste carro'),m.ok);
   else if(m.t==='ac'){applyAc(i,m);}
   else if(m.t==='offline')end('✕ O carro está desligado da internet agora.',false);};
  ws.onerror=function(){end('✕ Sem conexão com o servidor.',false);};
 },(cmd==='temp'||cmd==='fan')?700:0);}
var HOMEPOLL=null;
function startHomePoll(){stopHomePoll();HOMEPOLL=setInterval(refreshState,5000);}
function stopHomePoll(){if(HOMEPOLL){clearInterval(HOMEPOLL);HOMEPOLL=null;}}
function refreshState(){if(!T||document.hidden||!CARS.length)return;api('/c/api/me').then(function(r){(r.cars||[]).forEach(function(c){var i=-1;for(var k=0;k<CARS.length;k++){if(CARS[k].id===c.id){i=k;break;}}if(i<0)return;
 var cn=$('conn-'+i);if(cn)cn.innerHTML=c.online?'<span class="on">● Online agora</span>':'<span class="off">○ Desligado ou sem internet · último contato '+ago(c.seen)+'</span>';
 if(c.bat)CARS[i].bat=c.bat; if(c.trips)CARS[i].trips=c.trips; fillPainel(i);
 if(c.ac)applyAc(i,c.ac);});}).catch(function(){});}

/* bateria (telemetria) */
function nb(v,d){return v==null?'—':Number(v).toLocaleString('pt-BR',{minimumFractionDigits:d,maximumFractionDigits:d});}
function toggleBat(i){var el=$('bat-'+i),c=CARS[i];if(!el||!c)return;var open=el.classList.toggle('hide')===false;
 if(open&&!el._w)el._w=teleWidget(el,function(h){return api('/c/api/tele?car='+encodeURIComponent(c.id)+'&h='+h);},{noAlert:true});}

/* abas da ficha do carro */
function tab(i,name){var ns=['pa','cam','ct','pc','rv'];var tb=$('tb-'+i);if(tb){var bs=tb.getElementsByTagName('b');for(var k=0;k<bs.length;k++)bs[k].classList.toggle('on',ns[k]===name);}
 ns.forEach(function(n){var p=$('pn-'+i+'-'+n);if(p)p.classList.toggle('hide',n!==name);});
 if(name!=='cam'&&LIVE&&LIVE.i===i)stopLive('Transmissão encerrada.');
 if(name==='pa'){ensureHist(i);var M=LMAPS[i];if(M&&M.map)setTimeout(function(){try{M.map.invalidateSize();}catch(e){}},120);}
 if(name==='cam'){try{recRefresh(i);}catch(e){}}
 if(name==='pc')loadTrips(i);}
function ensureHist(i){var el=$('bat-'+i),c=CARS[i];if(!el||!c||el._w)return;
 el._w=teleWidget(el,function(h){return api('/c/api/tele?car='+encodeURIComponent(c.id)+'&h='+h);},{noAlert:true});}
function setTxt(id,t){var e=$(id);if(e)e.textContent=t;}
function fillPainel(i){var c=CARS[i];if(!c)return;var b=c.bat||{};
 var soc=b.soc!=null?Math.round(b.soc):null;
 var ring=$('ring-'+i);if(ring)ring.style.background=soc!=null?('conic-gradient(var(--ac) '+(soc*3.6)+'deg, var(--s2) 0)'):'var(--s2)';
 setTxt('soc-'+i,soc!=null?soc+'%':'—');
 setTxt('soh-'+i,b.soh!=null?('Saúde: '+b.soh+'%'):'');
 setTxt('gas-'+i,b.gas!=null?('\u26fd '+Math.round(b.gas)+'%'):'');
 (function(){var el=$('st-'+i);if(!el)return;var h='';
  // v228: leitura velha (>10 min) não vale como estado atual — evita "Ligado · parado" de horas atrás.
  var velha=b.ts&&(Date.now()-b.ts>10*60000);
  if(c.online&&velha){h='<span style="color:var(--mu)">Online \u00b7 aguardando leitura do carro</span>';}
  else if(c.online){
   var ign=(b.acc===1)?'Ligado':(b.acc===0?'Desligado':null);
   var act,acol;
   if(b.chg===1){act='\u26a1 Carregando';acol='#2bd67b';}
   else if(b.mov===1){act='\ud83d\ude97 Dirigindo';acol='var(--ac)';}
   else{act='\u23f8 Parado';acol='var(--mu)';}
   if(ign!=null){h='<span style="color:var(--tx);font-weight:600">'+ign+'</span><span style="color:var(--mu)"> \u00b7 </span><span style="color:'+acol+'">'+act+'</span>';}
   else{h='<span style="color:'+acol+'">'+act+'</span>';}
  }
  el.innerHTML=h;})();
 // Autonomia estimada pelo consumo real dos últimos 50 km rodados (até juntar 50 km, mistura com a do carro)
 var e=b.est;
 // Google híbrido: mostra autonomia combinada (rangeTot) + da bateria (range). Senão, só a do carro (range).
 setTxt('rngc-'+i, b.rangeTot!=null ? ('Combinada '+b.rangeTot+' km'+(b.range!=null?' · Bateria '+b.range+' km':'')) : (b.range!=null?(b.range+' km'):'—'));
 // Híbrido com gasolina (Jetour/Chery): mostra a autonomia elétrica e a da gasolina juntas
 if(b.rangeTot==null&&b.grange!=null){var rc=$('rngc-'+i);if(rc)rc.innerHTML='<div>\u26a1 '+(b.range!=null?b.range+' km':'—')+'</div><div style="color:#e0a640;margin-top:2px">\u26fd '+b.grange+' km</div>';}
 if(e&&e.km!=null){setTxt('rng-'+i,'≈ '+e.km+' km');
  setTxt('rngs-'+i,(e.cons!=null?('Seu consumo médio: '+nb(e.cons,1)+' kWh/100 km · '):'')+(e.base>=50?'últimos 50 km':('ainda aprendendo seu consumo ('+e.base+' de 50 km)')));}
 else{setTxt('rng-'+i,'—');setTxt('rngs-'+i,'Aparece depois que o carro rodar alguns km.');}
 setTxt('bt-'+i,b.btemp!=null?(b.btemp+' °C'):'—');
 setTxt('v12-'+i,b.v12!=null?(nb(b.v12,2)+' V'):'—');
 setTxt('odo-'+i,b.odo!=null?(nb(b.odo,1)+' km'):'—');
 (function(){var r=$('otr-'+i);if(r){r.style.display=b.otemp!=null?'':'none';if(b.otemp!=null)setTxt('ot-'+i,nb(b.otemp,1)+' °C');}
  (function(){var pr=$('pnr-'+i);if(!pr)return;var p=b.pneus;var ok=p&&p.length===4&&p.some(function(x){return x!=null;});pr.style.display=ok?'':'none';if(!ok)return;
   var f=function(x){return x==null?'—':x;};var el=$('pn-'+i);if(el)el.innerHTML='<span style="color:var(--mu);font-weight:500">Diant.</span> '+f(p[0])+' · '+f(p[1])+'<br><span style="color:var(--mu);font-weight:500">Tras.</span> '+f(p[2])+' · '+f(p[3]);})();
  var w=$('vdr-'+i);if(!w)return;var v=b.vidros;if(!v||v.length!==4){w.style.display='none';return;}w.style.display='';
  var nm=['motorista','passageiro','traseiro esq.','traseiro dir.'];var ab=[];v.forEach(function(x,k){if(x)ab.push(nm[k]);});
  var el=$('vd-'+i);if(el){el.textContent=ab.length?('Aberto: '+ab.join(', ')):'Todos fechados';el.style.color=ab.length?'#e0a640':'';}})();
 var tr=c.trips||{};
 setTxt('ta-'+i,(b.odo!=null&&tr.a!=null)?(nb(Math.max(0,b.odo-tr.a),1)+' km'):'—');
 setTxt('tb2-'+i,(b.odo!=null&&tr.b!=null)?(nb(Math.max(0,b.odo-tr.b),1)+' km'):'—');
 fillMapa(i,b);}
/* Mapa escuro (identidade Upgrade Lab) com marcador de carro, posição em tempo real. Move suave, sem recarregar. */
var LMAPS={};
function loadLeaflet(cb){
 if(window.L){cb();return;}
 if(window._llq){window._llq.push(cb);return;}
 window._llq=[cb];
 var css=document.createElement('link');css.rel='stylesheet';css.href='https://unpkg.com/leaflet@1.9.4/dist/leaflet.css';document.head.appendChild(css);
 var s=document.createElement('script');s.src='https://unpkg.com/leaflet@1.9.4/dist/leaflet.js';
 s.onload=function(){var q=window._llq||[];window._llq=null;q.forEach(function(f){try{f();}catch(e){}});};
 s.onerror=function(){window._llq=null;};
 document.head.appendChild(s);
}
function carMarkerIcon(){return L.divIcon({className:'',iconSize:[38,38],iconAnchor:[19,19],html:'<div style="width:38px;height:38px;border-radius:50%;background:var(--ac);border:2px solid #04201D;box-shadow:0 3px 12px rgba(0,0,0,.6);display:flex;align-items:center;justify-content:center"><svg width="22" height="22" viewBox="0 0 24 24" fill="#04201D"><path d="M18.92 6.01C18.72 5.42 18.16 5 17.5 5h-11c-.66 0-1.21.42-1.42 1.01L3 12v8c0 .55.45 1 1 1h1c.55 0 1-.45 1-1v-1h12v1c0 .55.45 1 1 1h1c.55 0 1-.45 1-1v-8l-2.08-5.99zM6.5 16c-.83 0-1.5-.67-1.5-1.5S5.67 13 6.5 13s1.5.67 1.5 1.5S7.33 16 6.5 16zm11 0c-.83 0-1.5-.67-1.5-1.5s.67-1.5 1.5-1.5 1.5.67 1.5 1.5-.67 1.5-1.5 1.5z"/></svg></div>'});}
function fillMapa(i,b){var mp=$('map-'+i);if(!mp||b.lat==null||b.lng==null)return;
 loadLeaflet(function(){
  if(!$('map-'+i))return;
  var M=LMAPS[i];
  if(M&&(!M.map||M.map.getContainer()!==mp)){try{M.map.remove();}catch(e){}M=null;delete LMAPS[i];}
  if(!M){
   mp.innerHTML='';
   if(!$('ulmapcss')){var st=document.createElement('style');st.id='ulmapcss';
    st.textContent='.ulmap .leaflet-tile-pane{filter:invert(1) hue-rotate(180deg) brightness(.92) contrast(.9) saturate(.82)}.ulmap .leaflet-control-zoom a{background:var(--s2);color:var(--tx);border-color:var(--bd)}.ulmap .leaflet-control-attribution{background:rgba(10,12,16,.7);color:var(--mu)}.ulmap .leaflet-control-attribution a{color:var(--ac)}';
    document.head.appendChild(st);}
   mp.classList.add('ulmap');
   var map=L.map(mp,{zoomControl:true,attributionControl:true,scrollWheelZoom:false,dragging:true}).setView([b.lat,b.lng],15);
   L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,subdomains:'abc',attribution:'© OpenStreetMap'}).addTo(map);
   var mk=L.marker([b.lat,b.lng],{icon:carMarkerIcon()}).addTo(map);
   M=LMAPS[i]={map:map,mk:mk,ll:''};
   setTimeout(function(){try{map.invalidateSize();}catch(e){}},150);
  }
  var key=b.lat.toFixed(5)+','+b.lng.toFixed(5);
  if(M.ll!==key){M.ll=key;M.mk.setLatLng([b.lat,b.lng]);
   try{if(!M.map.getBounds().pad(-0.25).contains([b.lat,b.lng]))M.map.panTo([b.lat,b.lng],{animate:true,duration:.7});}catch(e){}}
 });
}
/* Histórico de deslocamentos: lista de percursos + trajeto no mapa escuro */
var TRIPS={},TMAP={},TFILT={},TSCRUB={},TSEL={};
function ensureMapCss(){if($('ulmapcss'))return;var st=document.createElement('style');st.id='ulmapcss';
 st.textContent='.ulmap .leaflet-tile-pane{filter:invert(1) hue-rotate(180deg) brightness(.92) contrast(.9) saturate(.82)}.ulmap .leaflet-control-zoom a{background:var(--s2);color:var(--tx);border-color:var(--bd)}.ulmap .leaflet-control-attribution{background:rgba(10,12,16,.7);color:var(--mu)}.ulmap .leaflet-control-attribution a{color:var(--ac)}';
 document.head.appendChild(st);}
function tz2(n){return (n<10?'0':'')+n;}
function tHms(ms){var d=new Date(ms);return tz2(d.getHours())+':'+tz2(d.getMinutes())+':'+tz2(d.getSeconds());}
function tripData(ms){var d=new Date(ms);var dd=['Dom','Seg','Ter','Qua','Qui','Sex','Sáb'][d.getDay()];return dd+' '+tz2(d.getDate())+'/'+tz2(d.getMonth()+1);}
function tripHora(ms){var d=new Date(ms);return tz2(d.getHours())+':'+tz2(d.getMinutes());}
function tripDur(ms){var m=Math.round(ms/60000);if(m<1)return '<1 min';if(m<60)return m+' min';var h=Math.floor(m/60),mm=m%60;return h+' h'+(mm>0?' '+mm+' min':'');}
function loadTrips(i){var c=CARS[i];if(!c)return;var el=$('trips-'+i);if(!el)return;
 el.innerHTML='<div class="mut" style="padding:12px 10px;font-size:13px">Carregando percursos…</div>';
 api('/c/api/trips?car='+encodeURIComponent(c.id)).then(function(r){TRIPS[i]=r.trips||[];renderTrips(i);}).catch(function(x){el.innerHTML='<div class="mut" style="padding:12px 10px;font-size:13px">Não consegui carregar os percursos agora.</div>';});}
function tripModeBar(i){var md=(CARS[i]&&CARS[i].tripMode==='acc')?'acc':'move';
 var mk=function(m,lbl){var on=md===m;return '<button onclick="setTripMode('+i+',\\''+m+'\\')" style="flex:1;padding:8px;border:1px solid '+(on?'var(--ac)':'var(--bd)')+';border-radius:9px;background:'+(on?'var(--ac)':'var(--s2)')+';color:'+(on?'#04201D':'var(--tx)')+';font-weight:'+(on?700:500)+';font-size:12px;cursor:pointer">'+lbl+'</button>';};
 return '<div style="display:flex;gap:6px;margin:2px 0 6px">'+mk('move','Por viagem')+mk('acc','Por ignição')+'</div>'+
  '<div class="mut" style="font-size:11px;margin-bottom:12px;line-height:1.4">'+(md==='acc'?'Um percurso a cada vez que o carro liga até desligar.':'Um percurso a cada vez que o carro anda e para (paradas curtas não cortam).')+' O carro grava os dois modos ao mesmo tempo; aqui você escolhe qual ver.'+'</div>';}
function setTripMode(i,md){var c=CARS[i];if(!c)return;c.tripMode=md;var f=TFILT[i]||{};f.page=1;TFILT[i]=f;renderTrips(i);api('/c/api/trip-mode',{car:c.id,mode:md}).catch(function(x){alert(x.message||'Não consegui salvar o modo agora.');});}
function tripFilterBar(i){var f=TFILT[i]||{mode:'all'};
 var mk=function(mode,lbl){var on=(f.mode||'all')===mode;return '<button onclick="setTripFilterMode('+i+',\\''+mode+'\\')" style="flex:1;padding:7px;border:1px solid '+(on?'var(--ac)':'var(--bd)')+';border-radius:9px;background:'+(on?'var(--ac)':'var(--s2)')+';color:'+(on?'#04201D':'var(--tx)')+';font-weight:'+(on?700:500)+';font-size:12px;cursor:pointer">'+lbl+'</button>';};
 var h='<div style="display:flex;gap:6px;margin:0 0 8px">'+mk('all','Todos')+mk('day','Por dia')+'</div>';
 if((f.mode||'all')==='day'){var inp='padding:7px;border:1px solid var(--bd);border-radius:9px;background:var(--s2);color:var(--tx);font-size:12px';
  h+='<div style="display:flex;gap:6px;margin:0 0 10px;flex-wrap:wrap;align-items:center">'+
   '<input type="date" value="'+(f.day||'')+'" onchange="tripSetFilter('+i+',{day:this.value})" style="flex:1;min-width:130px;'+inp+'">'+
   '<input type="time" value="'+(f.from||'00:00')+'" onchange="tripSetFilter('+i+',{from:this.value})" style="'+inp+'">'+
   '<span style="color:var(--mu);font-size:12px">até</span>'+
   '<input type="time" value="'+(f.to||'23:59')+'" onchange="tripSetFilter('+i+',{to:this.value})" style="'+inp+'">'+
   '</div>';}
 return h;}
function setTripFilterMode(i,mode){var f=TFILT[i]||{};f.mode=mode;f.expanded=false;f.page=1;
 if(mode==='day'&&!f.day){var ts=TRIPS[i]||[];var d=new Date(ts.length?ts[0].start:Date.now());f.day=d.getFullYear()+'-'+tz2(d.getMonth()+1)+'-'+tz2(d.getDate());f.from=f.from||'00:00';f.to=f.to||'23:59';}
 TFILT[i]=f;renderTrips(i);}
function tripSetFilter(i,patch){var f=TFILT[i]||{mode:'day'};for(var k in patch)f[k]=patch[k];f.expanded=false;f.page=1;TFILT[i]=f;renderTrips(i);}
function tripExpand(i,v){var f=TFILT[i]||{};f.expanded=v;TFILT[i]=f;renderTrips(i);}
function renderTrips(i){var el=$('trips-'+i);if(!el)return;var ts=TRIPS[i]||[];var bar=tripModeBar(i)+tripFilterBar(i);
 if(!ts.length){tripMapClear(i);el.innerHTML=bar+'<div class="mut" style="padding:10px;font-size:13px;text-align:center;line-height:1.5">Nenhum percurso registrado ainda.<br>Os trajetos aparecem aqui depois que o carro andar.</div>';return;}
 var f=TFILT[i]||{};var ws=null,we=null;
 if(f.mode==='day'&&f.day){var dp=f.day.split('-'),fp=(f.from||'00:00').split(':'),tp=(f.to||'23:59').split(':');
  ws=new Date(+dp[0],+dp[1]-1,+dp[2],+fp[0],+fp[1],0,0).getTime();we=new Date(+dp[0],+dp[1]-1,+dp[2],+tp[0],+tp[1],59,999).getTime();}
 var selMode=(CARS[i]&&CARS[i].tripMode==='acc')?'acc':'move';
 var idx=[];for(var k=0;k<ts.length;k++){var t=ts[k];if((t.mode||'move')!==selMode)continue;if(ws!=null){if(!(t.start<we&&t.end>ws))continue;}idx.push(k);}
 if(!idx.length){tripMapClear(i);el.innerHTML=bar+'<div class="mut" style="padding:10px;font-size:13px;text-align:center;line-height:1.5">Nenhum percurso '+(selMode==='acc'?'por ignição':'por viagem')+(f.mode==='day'?' nesse período':'')+'.</div>';return;}
 var PER=5;var total=Math.max(1,Math.ceil(idx.length/PER));var cur=Math.min(f.page||1,total);f.page=cur;TFILT[i]=f;
 var startN=(cur-1)*PER;var pageIdx=idx.slice(startN,startN+PER);var h=bar;
 for(var z=0;z<pageIdx.length;z++){var k=pageIdx[z];var t=ts[k];
  var km=(t.km!=null?t.km:(t.distKm!=null?t.distKm:null));
  var cons=(km!=null&&t.kwh!=null&&km>0.5)?(t.kwh/km*100):null;
  h+='<div class="trow" data-tk="'+k+'" onclick="showTrip('+i+','+k+')" style="padding:11px 12px;border:1px solid var(--bd);border-radius:12px;margin-bottom:8px;cursor:pointer;background:var(--s2)">'+
   '<div style="display:flex;justify-content:space-between;align-items:baseline;gap:8px">'+
    '<b style="font-size:14px">'+tripData(t.start)+'</b>'+
    '<span style="color:var(--ac);font-weight:700;font-size:14px">'+(km!=null?nb(km,1)+' km':'—')+'</span></div>'+
   '<div class="mut" style="font-size:12px;margin-top:3px">'+tripHora(t.start)+' → '+tripHora(t.end)+' · '+tripDur(t.end-t.start)+'</div>'+
   '<div style="display:flex;gap:14px;margin-top:7px;font-size:12px;flex-wrap:wrap">'+
    (t.socUsed!=null&&t.socUsed>0?'<span>🔋 '+nb(t.socUsed,0)+'%</span>':'')+
    (t.kwh!=null?'<span>⚡ '+nb(t.kwh,1)+' kWh</span>':'')+
    (cons!=null?'<span>📊 '+nb(cons,1)+' kWh/100km</span>':'')+
    (t.litros!=null?'<span>⛽ '+nb(t.litros,2)+' L</span>':'')+
    (t.kml!=null?'<span>🛣️ '+nb(t.kml,1)+' km/l</span>':'')+'</div></div>';}
 h+=pgr(i,cur,total,'tripPage');
 h+=tripClearBtn(i,selMode);
 el.innerHTML=h;
 // v169: mostra no mapa o percurso selecionado (ou o mais recente da lista), sem precisar tocar
 var sel=(TSEL[i]!=null&&idx.indexOf(TSEL[i])>=0)?TSEL[i]:idx[0];showTrip(i,sel);}
function tripClearBtn(i,md){return '<button onclick="tripsClear('+i+',\\''+md+'\\')" style="width:100%;margin-top:10px;padding:9px;border:1px solid #7a2e2e;border-radius:10px;background:transparent;color:#ff8a8a;font-size:12px;font-weight:600;cursor:pointer">🗑 Limpar todo o histórico '+(md==='acc'?'por ignição':'por viagem')+'</button>';}
function tripsClear(i,md){var c=CARS[i];if(!c)return;var nm=(md==='acc'?'por ignição':'por viagem');
 if(!confirm('Apagar TODO o histórico de percursos '+nm+' deste carro? Os percursos do outro modo continuam. Não dá para desfazer.'))return;
 api('/c/api/trips-clear',{car:c.id,mode:md}).then(function(r){TRIPS[i]=r.trips||[];TSEL[i]=null;tripMapClear(i);renderTrips(i);}).catch(function(x){alert(x.message||'Não consegui limpar agora.');});}
function tripMapClear(i){var M=TMAP[i];if(M&&M.map){try{M.map.remove();}catch(e){}}delete TMAP[i];delete TSCRUB[i];
 var mp=$('tmap-'+i);if(mp){mp.innerHTML='';mp.style.height='0';}var sl=$('tslider-'+i);if(sl)sl.innerHTML='';}
function showTrip(i,k){var ts=TRIPS[i]||[];var t=ts[k];var mp=$('tmap-'+i);if(!mp)return;TSEL[i]=k;
 var rows=$('trips-'+i)?$('trips-'+i).getElementsByClassName('trow'):[];
 for(var z=0;z<rows.length;z++)rows[z].style.borderColor=(rows[z].getAttribute('data-tk')==String(k)?'var(--ac)':'var(--bd)');
 var sl=$('tslider-'+i);
 // sempre recomeça do zero (antes a mensagem "sem GPS" apagava o mapa por dentro e os próximos ficavam em branco)
 var old=TMAP[i];if(old&&old.map){try{old.map.remove();}catch(e){}}delete TMAP[i];delete TSCRUB[i];
 var pts=[],times=[];
 if(t&&t.pts){for(var q=0;q<t.pts.length;q++){var pp=t.pts[q];if(!pp||pp.length<2)continue;var la=Number(pp[0]),lo=Number(pp[1]);
  if(!isFinite(la)||!isFinite(lo)||(la===0&&lo===0)||Math.abs(la)>90||Math.abs(lo)>180)continue;
  pts.push([la,lo]);times.push((typeof pp[2]==='number')?pp[2]:null);}}
 var n=pts.length;
 for(var q2=0;q2<n;q2++){if(times[q2]==null)times[q2]=t.start+(t.end-t.start)*q2/Math.max(1,n-1);}
 if(n<1){mp.innerHTML='<div class="mut" style="padding:12px 10px;font-size:12px">Esse percurso não tem trajeto de GPS registrado.</div>';mp.style.height='auto';if(sl)sl.innerHTML='';return;}
 if(n===1){pts.push(pts[0]);times.push(times[0]);n=2;}
 mp.innerHTML='<div id="tmapc-'+i+'" class="ulmap" style="width:100%;height:280px"></div>';mp.style.height='280px';
 ensureMapCss();
 loadLeaflet(function(){
  var box=$('tmapc-'+i);if(!box||TSEL[i]!==k)return;
  var map=L.map(box,{zoomControl:true,attributionControl:true,scrollWheelZoom:false,dragging:true});
  L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,subdomains:'abc',attribution:'© OpenStreetMap'}).addTo(map);
  var ac=(getComputedStyle(document.documentElement).getPropertyValue('--ac')||'#19e3c3').trim()||'#19e3c3';
  var grp=L.featureGroup();
  L.polyline(pts,{color:ac,weight:5,opacity:.9}).addTo(grp);
  L.circleMarker(pts[0],{radius:6,color:'#fff',fillColor:'#f2c25b',fillOpacity:1,weight:2}).bindTooltip('Início '+tHms(times[0])).addTo(grp);
  L.circleMarker(pts[n-1],{radius:6,color:'#fff',fillColor:'#ff6b6b',fillOpacity:1,weight:2}).bindTooltip('Fim '+tHms(times[n-1])).addTo(grp);
  grp.addTo(map);
  // o carrinho anda pela rota conforme a barra de tempo (começa no fim do percurso)
  var car=L.marker(pts[n-1],{icon:carMarkerIcon(),zIndexOffset:1000}).addTo(map);
  TMAP[i]={map:map,layer:grp};TSCRUB[i]={pts:pts,times:times,marker:car};
  try{map.setView(pts[n-1],15);}catch(e){}
  var fit=function(){try{if(!$('tmapc-'+i))return;map.invalidateSize(true);var bb=grp.getBounds();if(bb&&bb.isValid())map.fitBounds(bb.pad(0.15),{maxZoom:17});}catch(e){}};
  fit();setTimeout(fit,150);setTimeout(fit,450);setTimeout(fit,1000);
  if(sl)sl.innerHTML='<div style="padding:2px 2px 0"><input type="range" min="0" max="1000" value="1000" oninput="tripScrub('+i+',this.value)" style="width:100%"><div style="display:flex;justify-content:space-between;font-size:11px;color:var(--mu);margin-top:2px"><span>'+tHms(times[0])+'</span><b id="tslbl-'+i+'" style="color:var(--ac)">'+tHms(times[n-1])+'</b><span>'+tHms(times[n-1])+'</span></div></div>';
 });}
function tripScrub(i,val){var S=TSCRUB[i];if(!S||!S.pts.length)return;var tm=S.times,pts=S.pts,n=pts.length;
 var t0=tm[0],t1=tm[n-1],tt=t0+(t1-t0)*(Number(val)/1000);
 var j=0;while(j<n-1&&tm[j+1]<tt)j++;
 var p;if(j>=n-1){p=pts[n-1];}else{var f=(tt-tm[j])/Math.max(1,(tm[j+1]-tm[j]));p=[pts[j][0]+(pts[j+1][0]-pts[j][0])*f,pts[j][1]+(pts[j+1][1]-pts[j][1])*f];}
 try{S.marker.setLatLng(p);}catch(e){}
 var lbl=$('tslbl-'+i);if(lbl)lbl.textContent=tHms(tt);}
function tripReset(i,which){var c=CARS[i];if(!c)return;if(!confirm('Zerar o Trip '+which.toUpperCase()+'? Isso reinicia km, kWh, bateria e tempo desse trip.'))return;api('/c/api/trip-reset',{car:c.id,trip:which}).then(function(r){c.trips=r.trips;fillPainel(i);}).catch(function(x){alert(x.message||'Não consegui zerar agora.');});}
function tripDetails(i,which){var c=CARS[i];if(!c)return;var b=c.bat||{},tr=c.trips||{};
 var base=tr[which],bKwh=tr[which+'Kwh'],bSoc=tr[which+'Soc'],bMs=tr[which+'Ms'],since=tr[which+'Ts'];
 var km=(b.odo!=null&&base!=null)?Math.max(0,b.odo-base):null;
 var kwh=(b.kwh!=null&&bKwh!=null)?Math.max(0,b.kwh-bKwh):null;
 var batt=(b.socUsedLife!=null&&bSoc!=null)?Math.max(0,b.socUsedLife-bSoc):null;
 var ms=(b.driveMsLife!=null&&bMs!=null)?Math.max(0,b.driveMsLife-bMs):null;
 var avg=(km!=null&&km>0.5&&kwh!=null)?(kwh/km*100):null;
 var faltaBase=(base==null)||(bKwh==null&&bSoc==null&&bMs==null);
 var row=function(lbl,val){return '<div style="display:flex;justify-content:space-between;align-items:baseline;padding:10px 0;border-bottom:1px solid var(--bd)"><span style="color:var(--mu);font-size:13px">'+lbl+'</span><b style="font-size:16px">'+val+'</b></div>';};
 var body=row('Distância',km!=null?nb(km,1)+' km':'—')+
  row('Bateria usada',batt!=null?nb(batt,0)+'%':'—')+
  row('Energia',kwh!=null?nb(kwh,1)+' kWh':'—')+
  row('Tempo dirigindo',ms!=null?tripDur(ms):'—')+
  row('Média',avg!=null?nb(avg,1)+' kWh/100km':'—');
 var nota=faltaBase?'<div class="mut" style="font-size:12px;margin-top:12px;line-height:1.5">Zere o Trip '+which.toUpperCase()+' uma vez para começar a medir bateria, energia e tempo. A partir daí os números se acumulam até você zerar de novo.</div>'
  :'<div class="mut" style="font-size:12px;margin-top:12px;line-height:1.5">Desde que você zerou'+(since?(' em '+tripData(since)+' '+tripHora(since)):'')+'. A bateria conta só as quedas (carregar não desconta), então pode passar de 100% em trips longos.</div>';
 var ov=document.createElement('div');ov.id='tripdet';ov.style.cssText='position:fixed;inset:0;z-index:3000;background:rgba(0,0,0,.55);display:flex;align-items:center;justify-content:center;padding:20px';
 ov.onclick=function(e){if(e.target===ov)closeTripDet();};
 ov.innerHTML='<div style="background:var(--s1);border:1px solid var(--bd);border-radius:16px;max-width:360px;width:100%;padding:18px 18px 16px"><div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px"><b style="font-size:17px">Trip '+which.toUpperCase()+'</b><button onclick="closeTripDet()" style="border:none;background:var(--s2);color:var(--tx);width:30px;height:30px;border-radius:50%;font-size:16px;cursor:pointer">×</button></div>'+body+nota+'<button class="btn btn-g" style="margin-top:14px" onclick="closeTripDet();tripReset('+i+',\\''+which+'\\')">Zerar Trip '+which.toUpperCase()+'</button></div>';
 document.body.appendChild(ov);}
function closeTripDet(){var o=$('tripdet');if(o)o.remove();}
/* envia um comando ao carro pelo canal ao vivo (mesma via dos controles) e mostra o resultado */
var CONSUMO=null;
var RECX=null;
var RECCLIPS={},RECARR={},RECPAGE={};
/* paginador: 5 por vez + abas numeradas (1 2 3 … com elipse). Args numéricos sem aspas. */
function pgr(i,cur,total,fn){if(total<=1)return '';var s={};s[1]=1;s[total]=1;s[cur]=1;if(cur-1>=1)s[cur-1]=1;if(cur+1<=total)s[cur+1]=1;
 var ks=Object.keys(s).map(Number).sort(function(a,b){return a-b;});var h='<div style="display:flex;flex-wrap:wrap;gap:6px;justify-content:center;margin:12px 0 2px">';var prev=0;
 for(var j=0;j<ks.length;j++){var p=ks[j];if(prev&&p-prev>1)h+='<span style="color:var(--mu);align-self:center;padding:0 2px">…</span>';var on=(p===cur);
  h+='<button onclick="'+fn+'('+i+','+p+')" style="min-width:34px;height:34px;border-radius:9px;font-size:14px;cursor:pointer;border:1px solid '+(on?'var(--ac)':'var(--bd)')+';background:'+(on?'var(--ac)':'transparent')+';color:'+(on?'#06281c':'var(--mu)')+';font-weight:'+(on?'700':'400')+'">'+p+'</button>';prev=p;}
 return h+'</div>';}
function recPage(i,p){RECPAGE[i]=p;recDrawPage(i);}
function tripPage(i,p){var f=TFILT[i]||{};f.page=p;TFILT[i]=f;renderTrips(i);}
var RECQ={};            // qualidade ativa por carro (0=Econômica,1=Alta,2=Máxima)
var RECFREE={};         // {free,total} em MB, do status do carro
var REC_BPS=[2500000,5000000,10000000];  // bitrate de cada qualidade (igual ao RecCam.Qual)
function recFmtGb(mb){if(mb==null)return'—';return (mb>=1024?(mb/1024).toFixed(mb<10240?1:0)+' GB':Math.round(mb)+' MB');}
function recEst(i){
  var e=$('recest-'+i);if(!e)return;
  var gb=parseFloat(($('recgb-'+i)||{}).value||0);
  var bps=REC_BPS[RECQ[i]||0];
  var horas=gb>0?(gb*8e9)/(bps*3600):0;        // GB → horas na qualidade atual
  var dur=horas>=1?horas.toFixed(horas<10?1:0)+' h':Math.round(horas*60)+' min';
  var f=RECFREE[i];
  var livre=f?(' · livre no carro: '+recFmtGb(f.free)+(f.total?' de '+recFmtGb(f.total):'')):'';
  e.textContent='≈ '+dur+' de gravação'+livre;
}
function bar(label,val,txt,pct,col){return '<div style="margin-bottom:11px"><div style="display:flex;justify-content:space-between;font-size:12.5px;margin-bottom:5px"><span>'+label+'</span><span style="color:var(--mu)">'+txt+'</span></div><div style="height:6px;background:var(--s2);border-radius:20px;overflow:hidden"><div style="width:'+pct+'%;height:100%;background:'+col+';border-radius:20px"></div></div></div>';}
function renderStats(i,d){var b=$('consumo-'+i);if(!b)return;var h='<div class="card" style="margin:8px 0 0"><div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:10px"><b style="font-size:14px">Consumo do veículo</b><button class="link" style="margin:0" onclick="closeConsumo()">Fechar</button></div>';
 if(d.cpu!=null)h+=bar('🧠 Processador',d.cpu,d.cpu+'%',Math.min(100,d.cpu),d.cpu>85?'#e05555':'#2bd67b');
 if(d.ramTot)h+=bar('💾 Memória do sistema',0,d.ramUsed+' / '+d.ramTot+' MB',Math.min(100,Math.round(d.ramUsed*100/d.ramTot)),'#3b82f6');
 if(d.temp!=null)h+=bar('🌡 Temperatura',d.temp,d.temp+' °C',Math.min(100,d.temp),d.temp>75?'#e05555':(d.temp>60?'#e0a640':'#2bd67b'));
 if(d.stTot)h+='<div style="display:flex;justify-content:space-between;font-size:12.5px;border-top:0.5px solid var(--bd);padding-top:10px"><span>🗄 Armazenamento</span><span style="color:var(--mu)">'+d.stFree+' GB livres de '+d.stTot+'</span></div>';
 h+='<div style="color:var(--mu);font-size:11px;margin-top:8px">Atualizando em tempo real…</div></div>';b.innerHTML=h;}
function openConsumo(i){var c=CARS[i];if(!c)return;try{closeConsumo();}catch(e){}var b=$('consumo-'+i);if(b)b.innerHTML='<div style="color:var(--mu);font-size:13px;margin:8px 0">⏳ Lendo o consumo do carro…</div>';
 var ws=new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/c/ws?car='+encodeURIComponent(c.id)+'&t='+encodeURIComponent(T));
 var L={ws:ws,i:i,timer:null};CONSUMO=L;
 var ask=function(){if(ws.readyState===1)try{ws.send(JSON.stringify({t:'ctl',cmd:'stats',n:0}));}catch(e){}};
 ws.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}
  if(m.t==='hello'){if(!m.online){if(b)b.innerHTML='<div style="color:var(--am);font-size:13px;margin:8px 0">O carro está desligado da internet agora.</div>';}else ask();}
  else if(m.t==='ctlres'&&m.ok&&m.msg){try{renderStats(i,JSON.parse(m.msg));}catch(x){}}
  else if(m.t==='offline'){if(b)b.innerHTML='<div style="color:var(--am);font-size:13px;margin:8px 0">O carro está desligado da internet agora.</div>';}};
 ws.onerror=function(){if(CONSUMO===L&&b)b.innerHTML='<div style="color:var(--am);font-size:13px;margin:8px 0">Sem conexão com o servidor.</div>';};
 L.timer=setInterval(ask,2000);}
function closeConsumo(){var L=CONSUMO;if(!L)return;CONSUMO=null;clearInterval(L.timer);try{L.ws.close();}catch(e){}var b=$('consumo-'+L.i);if(b)b.innerHTML='';}
function sendCarCmd(i,cmd,elId,okMsg,n){var c=CARS[i];if(!c)return;var st=elId?$(elId):null;if(st){st.innerHTML='<div style="color:var(--mu);font-size:13px;margin-bottom:10px">⏳ Enviando ao carro…</div>';}
 var done=false,ws=new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/c/ws?car='+encodeURIComponent(c.id)+'&t='+encodeURIComponent(T));
 var end=function(t,ok){if(done)return;done=true;clearTimeout(to);if(st)st.innerHTML='<div style="color:'+(ok?'var(--gr)':'var(--am)')+';font-size:13px;margin-bottom:10px">'+t+'</div>';try{ws.close();}catch(e){}};
 var to=setTimeout(function(){end('✕ O carro não respondeu. Tente de novo.',false);},30000);
 ws.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}
  if(m.t==='hello'){if(!m.online)end('✕ O carro está desligado da internet agora.',false);else ws.send(JSON.stringify({t:'ctl',cmd:cmd,n:n||0}));}
  else if(m.t==='ctlres')end(m.ok?('✓ '+(okMsg||'Feito')):('✕ '+(m.msg||'Não funcionou neste carro')),m.ok);
  else if(m.t==='offline')end('✕ O carro está desligado da internet agora.',false);};
 ws.onerror=function(){end('✕ Sem conexão com o servidor.',false);};}
/* Gravações (v189): controla o RecCam no carro pelo painel. */
/* v242: o limite de armazenamento nunca passa do espaço que o carro tem livre (+ o que as gravações já ocupam), deixando 1 GB de folga */
function recGbMax(i,j){var gb=$('recgb-'+i);if(!gb||j.freeMb==null)return;var cab=Math.floor(((j.freeMb||0)+(j.mb||0))/1024)-1;cab=Math.max(2,Math.min(128,cab-(cab%2)));gb.max=cab;var e=$('recgbmax-'+i);if(e)e.textContent='Máximo neste carro: '+cab+' GB (espaço livre na central)';}
function recAud(i,on){sendCarCmd(i,'rec_audio','recmsg-'+i,on?'Áudio ligado nas gravações.':'Áudio desligado nas gravações.',on?1:0);}
function recSeg(i,v){var n=Math.max(1,Math.min(10,Math.round(v)));recSegTxt(i,n);sendCarCmd(i,'rec_seg','recmsg-'+i,'Clipes de '+n+' min (vale a partir do próximo clipe).',n);}
function recSegTxt(i,n){var e=$('recsegtxt-'+i);if(e)e.textContent='Contínuo, em clipes de '+n+(n===1?' minuto':' minutos');}
function recGbLbl(i,v){var e=$('recgbv-'+i);if(e)e.textContent=Math.round(v)+' GB';recEst(i);}
function recActiveQ(i,n){RECQ[i]=n;var box=$('recq-'+i);if(!box)return;var bs=box.getElementsByTagName('button');for(var k=0;k<bs.length;k++){bs[k].style.cssText='flex:1;padding:7px;border-radius:7px;font-size:12px;cursor:pointer;'+(k===n?'background:var(--ac);color:#04201D;font-weight:600;border:1px solid var(--ac)':'background:transparent;color:var(--mu);border:1px solid var(--bd)');}recEst(i);}
var RECMODE={};
function sentToggle(i,on){sendCarCmd(i,on?'sent_on':'sent_off','sentmsg-'+i,on?'Sentinela ligado.':'Sentinela desligado.');}
function sentActive(i,n){var b=$('sents-'+i);if(!b)return;var bs=b.getElementsByTagName('button');for(var k=0;k<bs.length;k++)bs[k].className=(k===n?'on':'');}
function sentSens(i,n){sentActive(i,n);sendCarCmd(i,'sent_sens','sentmsg-'+i,'Sensibilidade atualizada.',n);}
function recToggle(i,on){sendCarCmd(i,on?'rec_on':'rec_off','recmsg-'+i,on?'Gravação ligada.':'Gravação desligada.');}
function recQ(i,n){recActiveQ(i,n);sendCarCmd(i,'rec_q','recmsg-'+i,'Qualidade atualizada.',n);}
function recGb(i,v){sendCarCmd(i,'rec_gb','recmsg-'+i,'Armazenamento atualizado.',Math.round(v));}
function recRefresh(i){var c=CARS[i];if(!c)return;recActiveQ(i,0);var s=$('recst-'+i);if(s)s.textContent='carregando…';
 var ws=new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/c/ws?car='+encodeURIComponent(c.id)+'&t='+encodeURIComponent(T));var done=false;
 var to=setTimeout(function(){if(!done&&s)s.textContent='';try{ws.close();}catch(e){}},12000);
 ws.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}
  if(m.t==='hello'){if(!m.online){if(s)s.textContent='carro offline';try{ws.close();}catch(e){}return;}ws.send(JSON.stringify({t:'ctl',cmd:'rec_get',n:0}));}
  else if(m.t==='ctlres'){done=true;clearTimeout(to);try{var j=JSON.parse(m.msg);var cb=$('recon-'+i);if(cb)cb.checked=!!j.on;var sb=$('senton-'+i);if(sb)sb.checked=!!j.sent;if(j.sentSens!=null)sentActive(i,j.sentSens);if(j.freeMb!=null||j.totalMb!=null)RECFREE[i]={free:j.freeMb,total:j.totalMb};recActiveQ(i,j.q==='MAXIMA'?2:(j.q==='ALTA'?1:0));var au=$('recaud-'+i);if(au&&j.audio!=null)au.checked=!!j.audio;var sg=$('recseg-'+i);if(sg&&j.seg){sg.value=j.seg;recSegTxt(i,j.seg);}var gb=$('recgb-'+i);if(gb){recGbMax(i,j);gb.value=Math.min(j.gb,gb.max);}recGbLbl(i,gb?gb.value:j.gb);if(s){s.textContent=j.running?('Gravando · '+(j.clips||0)+' clipes · '+(j.mb||0)+' MB'):'Parada';s.className='recx-pill'+(j.running?' rec':'');}}catch(x){if(s)s.textContent='';}try{ws.close();}catch(e){}}
  else if(m.t==='offline'){if(s)s.textContent='carro offline';try{ws.close();}catch(e){}}};
 ws.onerror=function(){if(s)s.textContent='';try{ws.close();}catch(e){}};}
function recWS(c){return new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/c/ws?car='+encodeURIComponent(c.id)+'&t='+encodeURIComponent(T));}
function recLoadList(i){var c=CARS[i];if(!c)return;var box=$('reclist-'+i);if(box)box.innerHTML='<div style="color:var(--mu)">⏳ Carregando…</div>';
 var ws=recWS(c);var done=false;var to=setTimeout(function(){if(!done&&box)box.innerHTML='<div style="color:var(--am)">✕ O carro não respondeu.</div>';try{ws.close();}catch(e){}},20000);
 ws.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}
  if(m.t==='hello'){if(!m.online){done=true;clearTimeout(to);if(box)box.innerHTML='<div style="color:var(--am)">✕ O carro está offline.</div>';try{ws.close();}catch(e){}return;}ws.send(JSON.stringify({t:'rec_list',m:RECMODE[i]||''}));}
  else if(m.t==='reclist'){done=true;clearTimeout(to);recRenderList(i,m);try{ws.close();}catch(e){}}
  else if(m.t==='offline'){done=true;clearTimeout(to);if(box)box.innerHTML='<div style="color:var(--am)">✕ O carro está offline.</div>';try{ws.close();}catch(e){}}};
 ws.onerror=function(){if(!done&&box)box.innerHTML='<div style="color:var(--am)">✕ Sem conexão.</div>';try{ws.close();}catch(e){}};}
function recRenderList(i,m){var box=$('reclist-'+i);if(!box)return;if(m.err){box.innerHTML='<div style="color:var(--am)">✕ '+esc(m.err)+'</div>';return;}
 var days=m.days||[];if(!days.length){RECCLIPS[i]=[];RECARR[i]=[];box.innerHTML='<div style="color:var(--mu)">'+(m.m==='s'?'Nenhum movimento gravado pelo sentinela ainda.':'Nenhuma gravação ainda. Ligue a gravação acima e deixe o carro ligado.')+'</div>';return;}
 var arr=[];for(var d=0;d<days.length;d++){var day=days[d];var cl=day.clips||[];for(var k=0;k<cl.length;k++){arr.push({day:day.day,t:cl[k].t,mb:cl[k].mb,kb:cl[k].kb,th:!!cl[k].th,f:cl[k].f});}}
 // v228: o carro já manda do mais novo para o mais velho (antes o reverse invertia)
 RECARR[i]=arr;RECCLIPS[i]=arr.map(function(x){return x.f;});RECPAGE[i]=1;
 recDrawPage(i);}
function recTab(i,n){var t=$('rectabs-'+i);if(t){var bs=t.getElementsByTagName('button');for(var k=0;k<bs.length;k++)bs[k].className=(k===n?'on':'');}
 var a=$('recpane0-'+i),b=$('recpane1-'+i);if(a)a.style.display=n===0?'':'none';if(b)b.style.display=n===1?'':'none';
 var nm=n===1?'s':'';if((RECMODE[i]||'')!==nm){RECMODE[i]=nm;RECARR[i]=null;var bx=$('reclist-'+i);if(bx)bx.innerHTML='<div class="recx-mu">Toque em “Atualizar” para carregar '+(nm?'os clipes do sentinela.':'as gravações do carro.')+'</div>';}}
var RECTH={};   // miniaturas já baixadas (f -> dataURL)
function recDayLbl(d){try{var p=d.split('-');var dt=new Date(+p[0],+p[1]-1,+p[2]);var hoje=new Date();var ont=new Date();ont.setDate(hoje.getDate()-1);
 if(dt.toDateString()===hoje.toDateString())return 'Hoje';if(dt.toDateString()===ont.toDateString())return 'Ontem';
 return dt.toLocaleDateString('pt-BR',{weekday:'long',day:'2-digit',month:'2-digit'});}catch(e){return d;}}
var DLSVG='<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3v12"/><path d="m7 10 5 5 5-5"/><path d="M5 21h14"/></svg>';
function recThumbs(i,list){var c=CARS[i];if(!c)return;var need=list.filter(function(x){return x.th&&!RECTH[x.f];});if(!need.length)return;
 var ws=recWS(c);var q=need.slice();var to=setTimeout(function(){try{ws.close();}catch(e){}},25000);
 var next=function(){var x=q.shift();if(!x){clearTimeout(to);try{ws.close();}catch(e){}return;}ws.send(JSON.stringify({t:'recthumb',f:x.f}));};
 ws.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}
  if(m.t==='hello'){if(!m.online){try{ws.close();}catch(e){}return;}next();}
  else if(m.t==='recthumb'){if(m.jpg){RECTH[m.f]='data:image/jpeg;base64,'+m.jpg;var im=document.querySelector('[data-th="'+CSS.escape(m.f)+'"]');if(im)im.innerHTML='<img src="'+RECTH[m.f]+'" alt=""><span class="play">▶</span>';}next();}};
 ws.onerror=function(){try{ws.close();}catch(e){}};}
function recDrawPage(i){var box=$('reclist-'+i);if(!box)return;var arr=RECARR[i]||[];var PER=8;var total=Math.max(1,Math.ceil(arr.length/PER));var cur=Math.min(RECPAGE[i]||1,total);RECPAGE[i]=cur;
 var start=(cur-1)*PER,slice=arr.slice(start,start+PER),h='',lastDay='';
 for(var z=0;z<slice.length;z++){var x=slice[z],idx=start+z;
  if(x.day!==lastDay){if(lastDay)h+='</div>';h+='<div class="recx-day">'+esc(recDayLbl(x.day))+'</div><div class="recx-grid">';lastDay=x.day;}
  var tam=x.kb!=null?(x.kb>=1024?(Math.round(x.kb/102.4)/10)+' MB':x.kb+' KB'):(x.mb+' MB');
  var th=RECTH[x.f]?('<img src="'+RECTH[x.f]+'" alt=""><span class="play">▶</span>'):'<span class="play">▶</span>';
  h+='<div class="recx-card"><div class="recx-th" data-th="'+esc(x.f)+'" onclick="recGet('+i+','+idx+',0)" title="Assistir">'+th+'</div>'+
     '<div class="recx-meta"><span><b>'+esc(String(x.t).slice(0,5))+'</b> <span class="recx-mu">· '+tam+'</span></span>'+
     '<button class="recx-dl" title="Baixar" aria-label="Baixar" onclick="recGet('+i+','+idx+',1)">'+DLSVG+'</button></div></div>';}
 if(lastDay)h+='</div>';
 h+=pgr(i,cur,total,'recPage');
 box.innerHTML=h;
 recThumbs(i,slice);}
/* v244: tocar/baixar por HTTP — o vídeo começa em segundos (toca enquanto chega) e o download vai para o
   gerenciador de downloads do celular (dá para sair do painel). Carro em versão antiga: cai no jeito anterior. */
function recGet(i,idx,mode){var c=CARS[i];if(!c)return;var f=(RECCLIPS[i]||[])[idx];if(!f)return;var down=(mode===1||mode==='down');
 recModalClose();recModal('<div style="color:var(--mu)">⏳ '+(down?'Preparando o download…':'Abrindo o vídeo…')+'</div>');
 var velho=function(){recGetWs(i,idx,mode);};
 api('/c/api/rec-ticket',{car:c.id,f:f}).then(function(r){if(!r||!r.url)throw 0;
  var ac=new AbortController();var to=setTimeout(function(){ac.abort();},12000);
  return fetch(r.url,{headers:{Range:'bytes=0-1'},signal:ac.signal}).then(function(x){clearTimeout(to);if(x.status!==206&&x.status!==200)throw 0;try{x.body&&x.body.cancel();}catch(e){}
   if(down){var a=document.createElement('a');a.href=r.url+'?dl=1';a.download=decodeURIComponent(r.url.split('/').pop());document.body.appendChild(a);a.click();a.remove();
    recModal('<div style="color:var(--gr);line-height:1.5">✓ Download iniciado.<br><span style="color:var(--mu);font-size:13px">Ele continua no gerenciador de downloads do celular — pode sair do painel e usar outros apps.</span></div>');setTimeout(recModalClose,4000);}
   else recModal('<video src="'+r.url+'" controls autoplay playsinline preload="auto" style="width:100%;border-radius:10px;background:#000;max-height:70vh"></video><div style="color:var(--mu);font-size:12px;margin-top:6px">O vídeo toca enquanto chega do carro; a velocidade depende da internet dele.</div>');});
 }).catch(velho);}
function recGetWs(i,idx,mode){var c=CARS[i];if(!c)return;var f=(RECCLIPS[i]||[])[idx];if(!f)return;var down=(mode===1||mode==='down');recModalClose();recModal('<div style="color:var(--mu)">⏳ Preparando… 0%</div>');
 var ws=recWS(c);RECX={ws:ws};var chunks=null,name='gravacao.mp4',nchunks=0,got=0,done=false;
 var fail=function(t){if(done)return;done=true;recModal('<div style="color:var(--am)">✕ '+esc(t)+'</div>');try{ws.close();}catch(e){}if(RECX&&RECX.ws===ws)RECX=null;};
 var to=setTimeout(function(){fail('O carro não respondeu.');},30000);
 ws.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}
  if(m.t==='hello'){if(!m.online){fail('O carro está offline.');return;}ws.send(JSON.stringify({t:'recfetch',f:f}));}
  else if(m.t==='recmeta'){clearTimeout(to);if(m.err){fail(m.err);return;}name=m.name||name;nchunks=m.chunks||0;chunks=new Array(nchunks);}
  else if(m.t==='recchunk'){if(!chunks)return;chunks[m.seq]=m.d;got++;try{ws.send(JSON.stringify({t:'recack',seq:m.seq}));}catch(e){}
    recModal('<div style="color:var(--mu)">⏳ '+(down?'Baixando':'Carregando')+'… '+Math.round(got*100/(nchunks||1))+'%</div>');
    if(m.last||got>=nchunks){done=true;try{ws.close();}catch(e){}if(RECX&&RECX.ws===ws)RECX=null;recAssemble(chunks,name,down);}}
  else if(m.t==='offline'){fail('O carro está offline.');}};
 ws.onerror=function(){fail('Sem conexão.');};}
function recAssemble(chunks,name,down){try{
  var parts=[];for(var k=0;k<chunks.length;k++){var s=chunks[k]||'';var b=atob(s);var u=new Uint8Array(b.length);for(var j=0;j<b.length;j++)u[j]=b.charCodeAt(j);parts.push(u);}
  var blob=new Blob(parts,{type:'video/mp4'});var url=URL.createObjectURL(blob);
  if(down){var a=document.createElement('a');a.href=url;a.download=name;document.body.appendChild(a);a.click();a.remove();setTimeout(function(){URL.revokeObjectURL(url);},60000);recModal('<div style="color:var(--gr)">✓ Baixado: '+esc(name)+'</div>');setTimeout(recModalClose,2500);}
  else{recModal('<video src="'+url+'" controls autoplay playsinline style="width:100%;border-radius:10px;background:#000;max-height:70vh"></video>');}
 }catch(e){recModal('<div style="color:var(--am)">✕ Falha ao montar o vídeo.</div>');}}
function recModal(html){var m=$('recmodal');if(!m){m=document.createElement('div');m.id='recmodal';m.style.cssText='position:fixed;inset:0;background:rgba(0,0,0,.78);display:flex;align-items:center;justify-content:center;z-index:9999;padding:16px';m.onclick=function(e){if(e.target===m)recModalClose();};document.body.appendChild(m);}
 m.innerHTML='<div style="background:var(--s1);border:1px solid var(--bd);border-radius:14px;padding:14px;max-width:560px;width:100%"><div style="display:flex;justify-content:flex-end;margin-bottom:6px"><button onclick="recModalClose()" style="background:none;border:none;color:var(--mu);font-size:20px;cursor:pointer">✕</button></div>'+html+'</div>';m.style.display='flex';}
function recModalClose(){if(RECX){try{RECX.ws.close();}catch(e){}RECX=null;}var m=$('recmodal');if(m)m.remove();}
function enterReview(i){if(!confirm('Entrar no modo revisão? Os seus apps somem da central e o papel de parede volta ao padrão da BYD até você encerrar.'))return;sendCarCmd(i,'review_on','revst-'+i,'Modo revisão ligado no carro.');}
function exitReview(i){sendCarCmd(i,'review_off','revst-'+i,'Modo revisão desligado — apps e papel de parede de volta.');}
function openAdv(i){askBox('⚠️ Atenção','Esse menu altera funções vitais do aplicativo. Use com cuidado para não desconfigurar o app do seu carro.','Entendi, abrir','Voltar',function(){$('revm-'+i).classList.add('hide');$('reva-'+i).classList.remove('hide');});}
function closeAdv(i){try{closeConsumo();}catch(e){}$('reva-'+i).classList.add('hide');$('revm-'+i).classList.remove('hide');}
function advCmd(i,cmd){
 if(cmd==='reboot_unit'&&!confirm('Reiniciar a central do carro? A tela vai desligar e voltar em ~1 min. Faça só com o carro parado.'))return;
 if(cmd==='mic_reset'&&!confirm('Reiniciar o microfone do carro?'))return;
 sendCarCmd(i,cmd,'advst-'+i,cmd==='reboot_unit'?'Central reiniciando — volta em ~1 min.':'Microfone reiniciado.');}
function remoteInfo(i){askBox('📲 Acesso remoto','Permite que a equipe Upgrade Lab veja a tela da central do seu carro e toque nela à distância, para dar suporte sem precisar ir até você.\\n\\nAo continuar, aparece um código de uso único. Passe esse código para a Upgrade Lab: ele vale só para uma sessão e expira assim que ela acabar. Antes de começar, a central do carro pergunta se você permite.','Continuar','Sair',function(){remoteCode(i);});}
var RCT={};
function remoteCode(i){var c=CARS[i];if(!c)return;var el=$('rcode-'+i);el.innerHTML='<div style="color:var(--mu);font-size:13px;margin-top:12px">Gerando código…</div>';
 api('/c/api/remote-code',{car:c.id}).then(function(r){var exp=Date.now()+(r.ttl||600)*1000;
  el.innerHTML='<div style="text-align:center;margin-top:12px;border-top:1px solid var(--bd);padding-top:14px"><div style="color:var(--mu);font-size:12.5px">Informe este código à Upgrade Lab</div>'+
   '<div style="font-size:34px;font-weight:700;letter-spacing:8px;color:var(--ac);margin:8px 0">'+esc(String(r.code).replace(/(\\d{3})(\\d{3})/,'$1 $2'))+'</div>'+
   '<div style="color:var(--mu);font-size:12px" id="rcexp-'+i+'"></div>'+
   '<button class="btn btn-g" style="margin-top:10px" onclick="remoteCancel('+i+')">Sair e cancelar o código</button></div>';
  clearInterval(RCT[i]);RCT[i]=setInterval(function(){var s=Math.round((exp-Date.now())/1000),e=$('rcexp-'+i);if(!e){clearInterval(RCT[i]);return;}
   if(s<=0){clearInterval(RCT[i]);el.innerHTML='<div style="color:var(--mu);font-size:12.5px;margin-top:12px">O código expirou. Toque em Acesso remoto para gerar outro.</div>';return;}
   e.textContent='Vale para uma sessão · expira em '+Math.floor(s/60)+':'+String(s%60).padStart(2,'0')+' se não for usado';},1000);
 }).catch(function(x){el.innerHTML='<div style="color:var(--rd);font-size:13px;margin-top:12px">'+esc(x.message||'Não consegui gerar o código.')+'</div>';});}
function remoteCancel(i){var c=CARS[i];clearInterval(RCT[i]);$('rcode-'+i).innerHTML='';if(c)api('/c/api/remote-cancel',{car:c.id}).catch(function(){});}
function askBox(title,text,ok,cancel,cb){var o=document.createElement('div');
 o.style.cssText='position:fixed;inset:0;background:rgba(0,0,0,.6);z-index:9999;display:flex;align-items:center;justify-content:center;padding:20px';
 o.innerHTML='<div style="background:var(--s1,#161d27);border:1px solid var(--bd);border-radius:14px;padding:18px;max-width:380px;width:100%"><b style="font-size:16px">'+esc(title)+'</b>'+
  '<div style="color:var(--mu);font-size:13.5px;line-height:1.55;margin-top:10px;white-space:pre-line">'+esc(text)+'</div>'+
  '<div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:16px"><button class="btn btn-g" style="margin:0" data-a="0">'+esc(cancel)+'</button><button class="btn btn-p" style="margin:0" data-a="1">'+esc(ok)+'</button></div></div>';
 o.addEventListener('click',function(e){var a=e.target.getAttribute&&e.target.getAttribute('data-a');if(e.target===o||a==='0'){o.remove();}else if(a==='1'){o.remove();cb();}});
 document.body.appendChild(o);}
function repairPerms(i){if(!confirm('Reativar as permissões (localização, câmera, microfone…) dos apps instalados? Reconcede só o que cada app já pede.'))return;sendCarCmd(i,'perms_repair','prepst-'+i,'Permissões dos apps reparadas.');}
function fixLoc(i){if(!confirm('Religar os serviços de localização do carro e devolver a localização aos apps?'))return;sendCarCmd(i,'loc_fix','locfst-'+i,'Localização do carro reparada.');}

/* editor de papel de parede: escolher imagem, enquadrar (paisagem) e aplicar na central */
var WALL={img:null,scale:1,ox:0,oy:0,drag:false,px:0,py:0,i:-1,orient:'land'};
function openWall(i){WALL={img:null,scale:1,ox:0,oy:0,drag:false,px:0,py:0,i:i,orient:'land'};
 var ov=document.createElement('div');ov.id='walled';ov.style.cssText='position:fixed;inset:0;z-index:80;background:var(--bg);overflow:auto;padding:calc(env(safe-area-inset-top) + 14px) 16px 24px';
 ov.innerHTML='<div style="max-width:460px;margin:0 auto"><div style="display:flex;align-items:center;gap:10px;margin-bottom:14px"><button class="btn-g" style="border:1px solid var(--bd);border-radius:10px;padding:8px 12px;color:var(--tx);background:var(--s2)" onclick="closeWall()">‹ Voltar</button><b style="font-size:17px">Papel de parede</b></div>'+
  '<input type="file" accept="image/*" id="wf" style="display:none" onchange="wallPick(event)">'+
  '<div style="display:flex;gap:6px;margin-bottom:10px">'+
   '<button id="wo-land" class="btn-g" style="flex:1;padding:8px;border:1px solid var(--ac);border-radius:9px;background:var(--ac);color:#04201D;font-weight:700;font-size:12.5px" onclick="wallOrient('+i+',\\'land\\')">🖥 Paisagem</button>'+
   '<button id="wo-port" class="btn-g" style="flex:1;padding:8px;border:1px solid var(--bd);border-radius:9px;background:var(--s2);color:var(--tx);font-weight:500;font-size:12.5px" onclick="wallOrient('+i+',\\'port\\')">📱 Retrato</button>'+
  '</div>'+
  '<button class="btn btn-p" style="margin-top:0" onclick="document.getElementById(\\'wf\\').click()">📷 Escolher foto da galeria</button>'+
  '<div style="display:flex;justify-content:center;margin-top:14px"><div id="wframe" style="position:relative;width:100%;aspect-ratio:16/9;background:#05070a;border-radius:14px;overflow:hidden;border:1px solid var(--bd);touch-action:none"><canvas id="wc" style="width:100%;height:100%;display:block"></canvas><div id="whint" style="position:absolute;inset:0;display:flex;align-items:center;justify-content:center;color:var(--mu);font-size:13px;text-align:center;padding:16px">Escolha uma foto para ver a prévia da tela do carro.</div></div></div>'+
  '<label style="margin-top:12px">Zoom</label><input type="range" id="wz" min="100" max="300" value="100" oninput="wallZoom(this.value)" style="width:100%">'+
  '<div style="font-size:11.5px;color:var(--fa);margin-top:6px">Arraste a imagem para posicionar. A prévia é do tamanho da tela da central. Use retrato se a sua tela fica em pé.</div>'+
  '<div id="wall-status" style="margin-top:12px"></div>'+
  '<button class="btn btn-p" id="wapply" onclick="wallApply('+i+')" disabled style="opacity:.5">Aplicar papel de parede</button>'+
  '<button class="btn btn-g" onclick="wallReset('+i+')">Voltar ao padrão da BYD</button>'+
  '<div class="sect" style="margin-top:20px">Histórico de fotos</div>'+
  '<div id="wall-hist"><div class="mut" style="font-size:12.5px;padding:4px 2px">Carregando…</div></div>'+
  '</div>';
 document.body.appendChild(ov);document.body.style.overflow='hidden';
 var fr=$('wframe');fr.addEventListener('pointerdown',wallDown);fr.addEventListener('pointermove',wallMove);fr.addEventListener('pointerup',wallUp);fr.addEventListener('pointercancel',wallUp);
 wallLoadHist(i);}
function closeWall(){var o=$('walled');if(o)o.remove();document.body.style.overflow='';}
function wallOrient(i,o){WALL.orient=o;WALL.scale=1;WALL.ox=0;WALL.oy=0;var z=$('wz');if(z)z.value=100;
 var fr=$('wframe');if(fr){fr.style.aspectRatio=(o==='port'?'9 / 16':'16 / 9');fr.style.maxWidth=(o==='port'?'248px':'none');}
 var bl=$('wo-land'),bp=$('wo-port');
 if(bl){bl.style.background=(o==='land'?'var(--ac)':'var(--s2)');bl.style.color=(o==='land'?'#04201D':'var(--tx)');bl.style.borderColor=(o==='land'?'var(--ac)':'var(--bd)');bl.style.fontWeight=(o==='land'?700:500);}
 if(bp){bp.style.background=(o==='port'?'var(--ac)':'var(--s2)');bp.style.color=(o==='port'?'#04201D':'var(--tx)');bp.style.borderColor=(o==='port'?'var(--ac)':'var(--bd)');bp.style.fontWeight=(o==='port'?700:500);}
 wallDraw();}
function wallPick(ev){var f=ev.target.files&&ev.target.files[0];if(!f)return;var img=new Image();img.onload=function(){WALL.img=img;WALL.scale=1;WALL.ox=0;WALL.oy=0;var z=$('wz');if(z)z.value=100;var h=$('whint');if(h)h.style.display='none';var a=$('wapply');if(a){a.disabled=false;a.style.opacity='1';}wallDraw();};img.src=URL.createObjectURL(f);}
function wallZoom(v){WALL.scale=Number(v)/100;wallDraw();}
function wallDown(e){WALL.drag=true;WALL.px=e.clientX;WALL.py=e.clientY;}
function wallMove(e){if(!WALL.drag)return;WALL.ox+=(e.clientX-WALL.px);WALL.oy+=(e.clientY-WALL.py);WALL.px=e.clientX;WALL.py=e.clientY;wallDraw();}
function wallUp(){WALL.drag=false;}
function wallGeom(fw,fh){var im=WALL.img,base=Math.max(fw/im.width,fh/im.height),s=base*WALL.scale,dw=im.width*s,dh=im.height*s;return {dw:dw,dh:dh,dx:(fw-dw)/2+WALL.ox,dy:(fh-dh)/2+WALL.oy};}
function wallDraw(){var cv=$('wc'),fr=$('wframe');if(!cv||!fr||!WALL.img)return;var fw=fr.clientWidth,fh=fr.clientHeight;cv.width=fw;cv.height=fh;var g=cv.getContext('2d');g.fillStyle='#05070a';g.fillRect(0,0,fw,fh);var q=wallGeom(fw,fh);g.drawImage(WALL.img,q.dx,q.dy,q.dw,q.dh);}
function wallApply(i){if(!WALL.img)return;var OW=(WALL.orient==='port'?1080:1920),OH=(WALL.orient==='port'?1920:1080),fr=$('wframe'),fw=fr.clientWidth,fh=fr.clientHeight,r=OW/fw;
 var oc=document.createElement('canvas');oc.width=OW;oc.height=OH;var g=oc.getContext('2d');g.fillStyle='#05070a';g.fillRect(0,0,OW,OH);var q=wallGeom(fw,fh);g.drawImage(WALL.img,q.dx*r,q.dy*r,q.dw*r,q.dh*r);
 var data=oc.toDataURL('image/jpeg',0.82);var b64=data.substring(data.indexOf(',')+1);
 var ts=document.createElement('canvas'),tl=220,tr=(OW>=OH?tl/OW:tl/OH);ts.width=Math.round(OW*tr);ts.height=Math.round(OH*tr);ts.getContext('2d').drawImage(oc,0,0,ts.width,ts.height);var thumb=ts.toDataURL('image/jpeg',0.6);
 var c=CARS[i];var st=$('wall-status');if(st)st.innerHTML='<div style="color:var(--mu);font-size:13px">⏳ Enviando a imagem…</div>';
 api('/c/api/wall-upload',{car:c.id,img:b64,thumb:thumb,orient:WALL.orient,w:OW,h:OH}).then(function(){sendCarCmd(i,'wallpaper','wall-status','Papel de parede aplicado no carro.');setTimeout(function(){wallLoadHist(i);},600);}).catch(function(x){if(st)st.innerHTML='<div style="color:var(--am);font-size:13px">✕ '+esc(x.message||'Falha ao enviar')+'</div>';});}
function wallLoadHist(i){var el=$('wall-hist');if(!el)return;var c=CARS[i];
 api('/c/api/wall-list?car='+encodeURIComponent(c.id)).then(function(r){wallRenderHist(i,r.items||[],r.current||'');}).catch(function(){el.innerHTML='<div class="mut" style="font-size:12.5px;padding:4px 2px">Não consegui carregar o histórico agora.</div>';});}
function wallRenderHist(i,items,current){var el=$('wall-hist');if(!el)return;
 if(!items.length){el.innerHTML='<div class="mut" style="font-size:12.5px;padding:4px 2px">Nenhuma foto ainda. As que você aplicar ficam guardadas aqui.</div>';return;}
 var h='<div style="display:flex;flex-wrap:wrap;gap:10px">';
 for(var k=0;k<items.length;k++){var e=items[k],cur=(e.k===current),ar=(e.orient==='port'?'9 / 16':'16 / 9'),wd=(e.orient==='port'?'64px':'112px');
  h+='<div style="position:relative;border-radius:10px;overflow:hidden;border:2px solid '+(cur?'var(--ac)':'var(--bd)')+';background:#05070a;width:'+wd+';aspect-ratio:'+ar+'">'+
   '<img src="'+e.thumb+'" style="width:100%;height:100%;object-fit:cover;display:block" onclick="wallUseHist('+i+',\\''+e.k+'\\')">'+
   (cur?'<div style="position:absolute;left:0;bottom:0;right:0;background:var(--ac);color:#04201D;font-size:9px;font-weight:700;text-align:center;padding:1px 0">ATUAL</div>':'')+
   '<button onclick="wallDelHist('+i+',\\''+e.k+'\\')" style="position:absolute;top:3px;right:3px;width:20px;height:20px;border:none;border-radius:50%;background:rgba(0,0,0,.6);color:#fff;font-size:13px;line-height:1;cursor:pointer;padding:0">×</button>'+
   '</div>';}
 h+='</div>';el.innerHTML=h;}
function wallUseHist(i,k){var c=CARS[i];var st=$('wall-status');if(st)st.innerHTML='<div style="color:var(--mu);font-size:13px">⏳ Reaplicando…</div>';
 api('/c/api/wall-apply',{car:c.id,k:k}).then(function(){sendCarCmd(i,'wallpaper','wall-status','Papel de parede aplicado no carro.');setTimeout(function(){wallLoadHist(i);},600);}).catch(function(x){if(st)st.innerHTML='<div style="color:var(--am);font-size:13px">✕ '+esc(x.message||'Falha')+'</div>';});}
function wallDelHist(i,k){if(!confirm('Excluir esta foto do histórico?'))return;var c=CARS[i];
 api('/c/api/wall-del',{car:c.id,k:k}).then(function(){wallLoadHist(i);}).catch(function(x){alert(x.message||'Não consegui excluir agora.');});}
function wallReset(i){if(!confirm('Voltar ao papel de parede de fábrica da BYD?'))return;sendCarCmd(i,'wallpaper_reset','wall-status','Papel de parede de fábrica restaurado.');}

/* esqueci a senha */
var FG={u:'',rt:''};
function fgStep(n){[1,2,3].forEach(function(k){$('fg'+k).classList.toggle('hide',k!==n);});$('fe').textContent='';}
function startForgot(){FG={u:'',rt:''};$('fu').value=$('lu').value||'';$('fc').value='';$('fp1').value='';$('fp2').value='';fgStep(1);show('forgot');}
function fgRequest(){var u=($('fu').value||'').trim().toLowerCase();if(u.indexOf('@')<0){$('fe').textContent='Digite o e-mail do seu login.';return;}var b=$('fb1');busy(b,true,'Enviando…');
 api('/c/api/reset-request',{user:u}).then(function(){FG.u=u;fgStep(2);}).catch(function(x){$('fe').textContent=x.message;}).then(function(){busy(b,false,'Enviar código');});}
function fgVerify(){var c=($('fc').value||'').replace(/[^0-9]/g,'');if(c.length!==6){$('fe').textContent='O código tem 6 dígitos.';return;}var b=$('fb2');busy(b,true,'Conferindo…');
 api('/c/api/reset-verify',{user:FG.u,code:c}).then(function(r){FG.rt=r.rt;fgStep(3);}).catch(function(x){$('fe').textContent=x.message;}).then(function(){busy(b,false,'Confirmar código');});}
function fgSet(){var p1=$('fp1').value,p2=$('fp2').value;if(p1.length<8){$('fe').textContent='A senha precisa ter pelo menos 8 caracteres.';return;}if(p1!==p2){$('fe').textContent='As duas senhas não são iguais.';return;}
 var b=$('fb3');busy(b,true,'Salvando…');
 api('/c/api/reset-set',{rt:FG.rt,pass:p1}).then(function(r){save(r.token,r.user);$('fp1').value='';$('fp2').value='';show('home');}).catch(function(x){$('fe').textContent=x.message;}).then(function(){busy(b,false,'Salvar senha nova');});}

/* câmeras ao vivo (WebRTC) */
var LIVE=null;
function ov(i,t){var o=$('ov-'+i);if(!o)return;o.textContent=t||'';o.style.display=t?'flex':'none';}
function fullV(v){try{if(v.webkitEnterFullscreen)v.webkitEnterFullscreen();else if(v.requestFullscreen)v.requestFullscreen();}catch(e){}}
function toggleLive(i){if(LIVE&&LIVE.i===i){stopLive('Transmissão encerrada.');return;}if(LIVE)stopLive();startLive(i);}
function startLive(i){var c=CARS[i];if(!c)return;var L={i:i,done:false,ice:[]};LIVE=L;
 $('pb-'+i).textContent='■ Parar';$('inf-'+i).textContent='';ov(i,'Conectando ao carro…');
 var ws=new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/c/ws?car='+encodeURIComponent(c.id)+'&t='+encodeURIComponent(T));L.ws=ws;
 var start=function(){clearTimeout(L.wd);L.wd=setTimeout(function(){if(L.done||L.got)return;L.tries=(L.tries||0)+1;if(L.tries<2){ov(i,'O carro está demorando para responder… tentando de novo');start();}else ov(i,'O carro não respondeu. Ele pode ter trocado de rede (Wi-Fi/dados) e está reconectando: toque em Parar e tente de novo em 1 minuto.');},12000);try{ws.send(JSON.stringify({t:'start',cam:L.want||'auto',size:($('sz-'+i)||{}).value||'auto',codec:($('cd-'+i)||{}).value||'auto'}));}catch(e){}};
 L.stats=setInterval(function(){statsTick(L);},2000);
 ws.onmessage=function(e){if(L.done)return;var m;try{m=JSON.parse(e.data);}catch(x){return;}
  if(m.t==='hello'){L.ice=m.ice||[];if(DIAG){var urls=[];L.ice.forEach(function(x){urls=urls.concat(x.urls||[]);});var turn=urls.filter(function(u){return /^turns?:/.test(u);}).length;$('inf-'+i).textContent=turn?('✓ TURN ativo ('+turn+' endereços de retransmissão)'):('✕ TURN não ativo — '+(m.iceErr||'motivo desconhecido'));}if(m.online){ov(i,'Ligando a câmera…');start();}else ov(i,'O carro está desligado ou sem internet. Pode esperar aqui: quando ele conectar, a imagem começa.');}
  else if(m.t==='online'){if(!L.pc){ov(i,'O carro conectou. Ligando a câmera…');start();}}
  else if(m.t==='offline'){dropPc(L);ov(i,'O carro desconectou (desligado ou sem internet). Esperando ele voltar…');}
  else if(m.t==='offer'){L.got=true;clearTimeout(L.wd);onOffer(L,m.sdp);}
  else if(m.t==='ac'){applyAc(i,m);}
  else if(m.t==='micretry'){AUTOMIC={i:i,tries:(AUTOMIC&&AUTOMIC.i===i?AUTOMIC.tries:0)+1};$('inf-'+i).textContent='🎤 Ajustando o microfone deste carro…';if(AUTOMIC.tries<=7){stopLive();setTimeout(function(){startLive(i);},1500);}else{AUTOMIC=null;micUi(i,false);}}
  else if(m.t==='mic'){if(!m.ok){L.mic=false;AUTOMIC=null;audioStop(L);micUi(i,false);$('inf-'+i).textContent='🎤 Microfone: '+(m.msg||'não funcionou neste carro');}else{AUTOMIC=null;L.mic=m.on;micUi(i,m.on);$('inf-'+i).textContent='';if(!m.on)audioStop(L);}}
  else if(m.t==='info'){L.cam=m.cam;try{camRotApply(i,m.cam);}catch(e){}$('inf-'+i).textContent=DIAG?('Câmera: '+(m.cam||'?')+(m.real&&m.real!==m.cam?(' ('+m.real+')'):'')+(m.w?(' · '+m.w+'×'+m.h):'')+(m.def?(' · padrão da câmera '+m.def):'')):('📷 '+camName(m.cam||''));
   var cs=(m.cams||[]).filter(function(k){return DIAG||k.indexOf('id:')!==0;});
   if(!DIAG){var dir=['v:front','v:rear','v:left','v:right'];if(dir.every(function(d){return cs.indexOf(d)>=0;}))cs=dir.concat(cs.indexOf('v:360')>=0?['v:360']:[]);}
   L.cams=cs;
   var chips=cs.map(function(k,j){return '<button class="chip'+(k===m.cam?' sel':'')+'" onclick="pickCam('+i+','+j+',true)">'+camName(k)+'</button>';}).join('');
   $('cams-'+i).innerHTML=cs.length<2&&!DIAG?'':chips;
   if(AUTOMIC&&AUTOMIC.i===i&&!L.mic)setTimeout(function(){if(LIVE&&LIVE.i===i&&!LIVE.mic)toggleMic(i);},900);
   $('fsb-'+i).innerHTML=(cs.length<2?'':chips)+'<button class="fsx" id="micf-'+i+'" onclick="toggleMic('+i+')">'+(LIVE&&LIVE.mic?'🔇 Parar de ouvir':'🎤 Ouvir o carro')+'</button><button class="fsx" onclick="closeFull()">✕ Sair</button>';
   setGrid(L,m.layout==='strip4'?m.tiles:null);
   var sz=$('sz-'+i);if(sz&&m.size)sz.value=m.size;}
  else if(m.t==='stats'){L.car=m;}
  else if(m.t==='error'){L.got=true;clearTimeout(L.wd);var em=m.code==='lowbat'?'🛡 Câmeras indisponíveis: bateria de tração abaixo de 5%. Carregue o carro para voltar a ver as câmeras.':'O carro avisou: '+(m.msg||'erro');ov(i,em);if(m.code==='lowbat'||m.code==='crashloop')stopLive(em);}
 };
 ws.onclose=function(ev){if(!L.done)stopLive(ev.code===1006?'Sem conexão com o servidor. Toque em Ver ao vivo para tentar de novo.':'Conexão encerrada. Toque em Ver ao vivo para tentar de novo.');};
 L.timer=setTimeout(function(){stopLive('Sessão encerrada após 5 minutos (para economizar dados). Toque para ver de novo.');},5*60*1000);
}
function gathered(pc,ms){return new Promise(function(res){if(pc.iceGatheringState==='complete')return res();var t=setTimeout(res,ms);
 pc.addEventListener('icegatheringstatechange',function(){if(pc.iceGatheringState==='complete'){clearTimeout(t);res();}});});}
function onOffer(L,sdp){dropPc(L);var pc=new RTCPeerConnection({iceServers:L.ice});L.pc=pc;var v=$('vid-'+L.i);
 try{var dc=pc.createDataChannel('mic',{negotiated:true,id:0,ordered:false,maxRetransmits:0});dc.binaryType='arraybuffer';L.dc=dc;dc.onmessage=function(ev){playPcm(L,ev.data);};}catch(e){}
 pc.ontrack=function(e){if(!v)return;L.ms=L.ms||new MediaStream();if(L.ms.getTracks().indexOf(e.track)<0)L.ms.addTrack(e.track);if(v.srcObject!==L.ms)v.srcObject=L.ms;v.muted=!L.mic;var p=v.play();if(p&&p.catch)p.catch(function(){});};
 pc.onconnectionstatechange=function(){if(L.pc!==pc)return;var s=pc.connectionState;
  if(s==='connected')ov(L.i,'');else if(s==='failed')ov(L.i,'Não consegui receber o vídeo nesta rede. Tente de novo (ou em outra rede).');else if(s==='disconnected')ov(L.i,'Sinal instável…');};
 pc.setRemoteDescription({type:'offer',sdp:sdp}).then(function(){return pc.createAnswer();}).then(function(a){return pc.setLocalDescription(a);})
  .then(function(){return gathered(pc,2500);}).then(function(){if(L.done||L.pc!==pc)return;L.ws.send(JSON.stringify({t:'answer',sdp:pc.localDescription.sdp}));ov(L.i,'Conectando o vídeo…');})
  .catch(function(e){ov(L.i,'Erro ao abrir o vídeo: '+(e&&e.message||e));});}
var CAMN={'c2:all':'Todas','v:360':'Todas','v:front':'Frente','v:rear':'Ré','v:left':'Esquerda','v:right':'Direita',rvs:'Ré',rear:'Ré',front:'Frente',pano_h:'Todas','pano_l':'Todas',byd_apa:'Todas',apa:'Todas',rf:'Direita',dms:'Motorista',face:'Rosto','g:avm':'Todas','g:rvc':'Ré','g:left':'Esquerda','g:right':'Direita'};
function camName(k){return CAMN[k]||(k.indexOf('id:')===0?('Câmera '+k.slice(3)):k.indexOf('c2:')===0?('Câmera '+k.slice(3)):k);}
function camRotApply(i,cam){var c=CARS[i];var r=(c&&c.camRot&&c.camRot[cam])||'0';
 var t=(r.indexOf('180')===0?'rotate(180deg)':'')+(r.slice(-1)==='m'?' scaleX(-1)':'');
 ['vid-'+i,'cv-'+i].forEach(function(id){var e=$(id);if(e)e.style.transform=t;});
 var b=$('rotb-'+i);if(b)b.style.display=cam?'':'none';}
function camRotNext(i){var L=LIVE;var c=CARS[i];if(!c||!L||L.i!==i||!L.cam)return;c.camRot=c.camRot||{};
 var ord=['0','180','0m','180m'];var cur=c.camRot[L.cam]||'0';var nx=ord[(ord.indexOf(cur)+1)%ord.length];
 if(nx==='0')delete c.camRot[L.cam];else c.camRot[L.cam]=nx;camRotApply(i,L.cam);
 api('/c/api/cam-rot',{car:c.id,cam:L.cam,rot:nx}).catch(function(){});}
function pickCam(i,j,full){var L=LIVE;if(!L||L.i!==i)return;if(full)openFull(i);if(j!=null&&L.cams)L.want=L.cams[j];var sz=($('sz-'+i)||{}).value||'auto';
 try{L.ws.send(JSON.stringify({t:'cam',cam:L.want||L.cam||'auto',size:sz}));}catch(e){}ov(i,'Trocando de câmera…');setTimeout(function(){if(LIVE===L&&L.pc&&L.pc.connectionState==='connected')ov(i,'');},2500);}
function statsTick(L){var el=$('sta-'+L.i);if(!el)return;var c=L.car;
 var car=c?('Carro: câmera '+c.fps+' q/s'+(c.ow?(' · envia '+c.ow+'×'+c.oh+' '+Math.round(c.ofps||0)+' q/s'):'')+(c.kbps!=null?(' '+c.kbps+' kbps'):'')+(c.codec?(' · '+String(c.codec).replace('video/','')):'')+(c.enc?(' ('+c.enc+')'):'')+(c.lim&&c.lim!=='none'?(' · limitado por: '+(c.lim==='bandwidth'?'internet':c.lim==='cpu'?'processador':c.lim)):'')+(c.aob?(' · banda '+Math.round(c.aob)+' kbps'):'')+(c.net?(' · rede '+c.net):'')):'Carro: aguardando…';
 if(!L.pc){el.textContent=car;return;}
 L.pc.getStats().then(function(r){var t='';r.forEach(function(s){if(s.type==='inbound-rtp'&&s.kind==='video'){var kb=L.lastB!=null?Math.round((s.bytesReceived-L.lastB)*8/2000):0;L.lastB=s.bytesReceived;
   t=' — Celular: '+(s.framesPerSecond||0)+' q/s'+(s.frameWidth?(', '+s.frameWidth+'×'+s.frameHeight):'')+', '+kb+' kbps';}});el.textContent=car+t;}).catch(function(){});}
function restartLive(i){if(LIVE&&LIVE.i===i){stopLive();startLive(i);}}
/* 360: a faixa com as 4 câmeras vira uma grade 2x2 (Frente | Ré / Esquerda | Direita) */
var GRID_ORDER=[['v:front','Frente'],['v:rear','Ré'],['v:left','Esquerda'],['v:right','Direita']];
function setGrid(L,tiles){L.tiles=tiles;var cv=$('cv-'+L.i);if(!cv)return;cv.style.display=tiles?'block':'none';if(tiles&&!L.raf)gridLoop(L);}
function gridLoop(L){L.raf=0;if(L.done||!L.tiles||LIVE!==L)return;var v=$('vid-'+L.i),cv=$('cv-'+L.i);
 if(v&&cv&&v.videoWidth){var vw=v.videoWidth,vh=v.videoHeight,tw=Math.floor(vw/4);
  if(cv.width!==tw*2||cv.height!==vh*2){cv.width=tw*2;cv.height=vh*2;}
  var g=cv.getContext('2d');g.fillStyle='#000';g.fillRect(0,0,cv.width,cv.height);
  GRID_ORDER.forEach(function(o,k){var off=L.tiles[o[0]];if(off==null)return;var dx=(k%2)*tw,dy=Math.floor(k/2)*vh;
   g.drawImage(v,Math.round(off*vw),0,tw,vh,dx,dy,tw,vh);
   var fs=Math.max(14,Math.round(vh/14));g.font='600 '+fs+'px -apple-system,Roboto,sans-serif';var tw2=g.measureText(o[1]).width;
   g.fillStyle='rgba(0,0,0,.55)';g.fillRect(dx+8,dy+8,tw2+fs,fs*1.6);g.fillStyle='#fff';g.fillText(o[1],dx+8+fs/2,dy+8+fs*1.15);});
  g.fillStyle='#000';g.fillRect(tw-1,0,2,cv.height);g.fillRect(0,vh-1,cv.width,2);}
 L.raf=requestAnimationFrame(function(){gridLoop(L);});}
/* tela cheia: o quadro do vídeo cobre a tela; no Android tenta tela cheia de verdade e deitar a tela */
var FS=null;
function openFull(i){var el=$('live-'+i);if(!el||!LIVE||LIVE.i!==i)return;if(FS===i)return;FS=i;el.classList.add('fs');document.body.style.overflow='hidden';
 try{if(el.requestFullscreen){var pr=el.requestFullscreen();if(pr&&pr.then)pr.then(function(){try{screen.orientation.lock('landscape').catch(function(){});}catch(e){}}).catch(function(){});}}catch(e){}}
function closeFull(){if(FS==null)return;var el=$('live-'+FS);FS=null;if(el)el.classList.remove('fs');document.body.style.overflow='';
 try{if(screen.orientation&&screen.orientation.unlock)screen.orientation.unlock();}catch(e){}
 try{if(document.fullscreenElement)document.exitFullscreen();}catch(e){}}
document.addEventListener('fullscreenchange',function(){if(!document.fullscreenElement&&FS!=null)closeFull();});
function dropPc(L){audioStop(L);if(L.pc){try{L.pc.close();}catch(e){}L.pc=null;}L.dc=null;L.ms=null;L.mic=false;micUi(L.i,false);var v=$('vid-'+L.i);if(v){v.srcObject=null;v.muted=true;}}
/* áudio do carro (PCM 16 kHz mono pelo canal de dados) tocado via Web Audio */
function audioStop(L){if(L&&L.ac){try{L.ac.close();}catch(e){}L.ac=null;L.nextT=0;L.out=null;}}
// v169: reforço de volume no celular — ganho 1,8x + compressor (sobe a fala baixa sem estourar a alta)
function audioOut(L){var ac=L.ac;if(L.out&&L.outAc===ac)return L.out;
 try{var g=ac.createGain();g.gain.value=1.8;var cp=ac.createDynamicsCompressor();
  cp.threshold.value=-24;cp.knee.value=12;cp.ratio.value=6;cp.attack.value=0.005;cp.release.value=0.2;
  g.connect(cp);cp.connect(ac.destination);L.out=g;L.outAc=ac;return g;}catch(e){return ac.destination;}}
function playPcm(L,buf){try{
 if(!L.mic)return;
 if(!L.ac){var AC=window.AudioContext||window.webkitAudioContext;if(!AC)return;L.ac=new AC();L.nextT=0;}
 var ac=L.ac;if(ac.state==='suspended')ac.resume();
 var pcm=new Int16Array(buf);if(!pcm.length)return;var f=new Float32Array(pcm.length);for(var i=0;i<pcm.length;i++)f[i]=pcm[i]/32768;
 var ab=ac.createBuffer(1,f.length,16000);ab.copyToChannel(f,0);
 var src=ac.createBufferSource();src.buffer=ab;src.connect(audioOut(L));
 var now=ac.currentTime;if(!L.nextT||L.nextT<now+0.02)L.nextT=now+0.12;  // buffer de ~120 ms contra engasgos
 src.start(L.nextT);L.nextT+=ab.duration;
}catch(e){}}
/* microfone do carro */
var AUTOMIC=null;
function micUi(i,on,busy){['mic-'+i,'micf-'+i].forEach(function(id){var b=$(id);if(!b)return;b.textContent=busy?'⏳ Ligando o microfone…':(on?'🔇 Parar de ouvir':'🎤 Ouvir o carro');b.classList.toggle('on',!!on);});}
function toggleMic(i){var L=LIVE;if(!L||L.i!==i||!L.ws||L.ws.readyState!==1){alert('Abra a câmera ao vivo primeiro.');return;}
 var on=!L.mic;L.mic=on;
 if(on){try{var AC=window.AudioContext||window.webkitAudioContext;if(AC){if(!L.ac)L.ac=new AC();if(L.ac.state==='suspended')L.ac.resume();L.nextT=0;}}catch(e){}}else audioStop(L);
 micUi(i,on,on);L.ws.send(JSON.stringify({t:'mic',on:on}));}
function stopLive(msg){var L=LIVE;if(!L)return;closeFull();if(L.raf)cancelAnimationFrame(L.raf);var cv=$('cv-'+L.i);if(cv)cv.style.display='none';L.done=true;LIVE=null;clearTimeout(L.timer);clearTimeout(L.wd);clearInterval(L.stats);var se=$('sta-'+L.i);if(se)se.textContent='';
 try{L.ws.send(JSON.stringify({t:'stop'}));}catch(e){}try{L.ws.close();}catch(e){}dropPc(L);
 var b=$('pb-'+L.i);if(b)b.textContent='▶ Ver ao vivo';ov(L.i,msg||'📷 Toque em “Ver ao vivo”');}
document.addEventListener('visibilitychange',function(){if(document.hidden&&LIVE)stopLive('Pausado ao sair do app. Toque para ver de novo.');});

/* instalar na tela de início */
var deferred=null;
function standalone(){return (window.matchMedia&&matchMedia('(display-mode: standalone)').matches)||navigator.standalone===true;}
function hideInstall(){$('install').classList.add('hide');try{localStorage.setItem('ubyd_c_nohint','1');}catch(e){}}
function maybeHint(){var off=false;try{off=localStorage.getItem('ubyd_c_nohint')==='1';}catch(e){}if(standalone()||off)return;
 var ua=navigator.userAgent||'';var ios=/iPhone|iPad|iPod/.test(ua)||(navigator.platform==='MacIntel'&&navigator.maxTouchPoints>1);
 if(ios){$('install-txt').innerHTML='<b>Instale como app:</b> toque em <b>Compartilhar</b> (o quadrado com a seta ⬆) e depois em <b>“Adicionar à Tela de Início”</b>.'+(/CriOS|FxiOS|EdgiOS/.test(ua)?'<br>Abra este endereço no <b>Safari</b> para conseguir instalar.':'');$('install').classList.remove('hide');}}
window.addEventListener('beforeinstallprompt',function(e){e.preventDefault();deferred=e;if(standalone())return;
 $('install-txt').innerHTML='<b>Instale como app</b> para abrir direto da tela inicial.<button class="btn btn-p" style="margin-top:10px;padding:11px" onclick="doInstall()">Instalar app</button>';$('install').classList.remove('hide');});
function doInstall(){if(!deferred)return;deferred.prompt();deferred.userChoice.then(function(){deferred=null;$('install').classList.add('hide');});}
if('serviceWorker' in navigator){navigator.serviceWorker.register('/c/sw.js',{scope:'/c/'}).catch(function(){});}
maybeHint();
show(T?'home':'login');
</script><script>${TELE_UI_JS}</script></body></html>`;
