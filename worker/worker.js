/*  Upgrade Lab — Painel de Ativação + API + Arquivos  (Cloudflare Worker)
 *  Bindings (ver wrangler.toml):
 *    - KV namespace  -> variável "KV"
 *    - R2 bucket     -> variável "FILES"   (catálogo, ícones e APKs)
 *    - Secret        -> variável "SECRET"  (qualquer texto longo e aleatório)
 *  Usuários permitidos: euler, luis, richard (senha definida no 1º login).
 *  Aba "Arquivos" (subir/apagar no R2): só FILE_ADMINS.
 */

import { handleClient, handleMonitorStaff, handleCarWs, handleCarLink } from './cliente.js';
import { CHERY_HTML } from './chery.js';
import { TELE_UI_JS } from './tele.js';
export { CarHub } from './cliente.js';

const USERS = ['euler', 'luis', 'richard'];
const FILE_ADMINS = ['euler', 'luis'];
// E-mails dos administradores — para onde vai o código de redefinição de senha (nunca aparece no painel).
const ADMIN_EMAILS = {
  euler: 'eulerfilhogontijodamata@gmail.com',
  luis: 'luisvinicius.carmo@gmail.com',
  richard: 'richardfeijojpa@icloud.com'
};
const ARESET_TTL_S = 24 * 60 * 60;   // código de nova senha vale 24 h
const ARESET_MAX_TRIES = 5;
const PLANS = ['basico', 'intermediario', 'premium'];
const GROUPS = ['byd_simples', 'byd_google', 'chery', 'geely'];
const TOKEN_TTL_MS = 1000 * 60 * 60 * 12; // 12h
const SEEN_MIN_MS = 1000 * 60 * 30;       // só regrava o "visto" se passou 30 min (poupa gravações no KV)
const CMD_TTL_MS  = 1000 * 60 * 10;       // comando pendente (ex.: setar Device Owner) expira em 10 min
function planLabel(p){ return p==='premium' ? 'Premium' : p==='intermediario' ? 'Intermediário' : 'Básico'; }
function grupoLabel(g){ return g==='byd_google' ? 'BYD · Google' : g==='chery' ? 'Chery' : g==='geely' ? 'Geely' : 'BYD · Simples'; }

/* ---------- cripto ---------- */
function toHex(buf){ return [...new Uint8Array(buf)].map(b=>b.toString(16).padStart(2,'0')).join(''); }
async function sha256Hex(str){
  const d = new TextEncoder().encode(str);
  return toHex(await crypto.subtle.digest('SHA-256', d));
}
async function hmacHex(secret, msg){
  const key = await crypto.subtle.importKey('raw', new TextEncoder().encode(secret), {name:'HMAC',hash:'SHA-256'}, false, ['sign']);
  const sig = await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(msg));
  return toHex(sig);
}
async function hashPw(secret, user, pass){ return sha256Hex(secret + ':' + user + ':' + pass); }

async function makeToken(secret, user){
  const body = user + '.' + (Date.now() + TOKEN_TTL_MS);
  const sig = await hmacHex(secret, body);
  return btoa(body) + '.' + sig;
}
async function verifyToken(secret, token){
  try{
    const parts = (token||'').split('.');
    if(parts.length !== 2) return null;
    const body = atob(parts[0]);
    const sig = await hmacHex(secret, body);
    if(sig !== parts[1]) return null;
    const i = body.lastIndexOf('.');
    const user = body.slice(0, i);
    const exp = Number(body.slice(i+1));
    if(!exp || Date.now() > exp) return null;
    if(USERS.indexOf(user) < 0) return null;
    return user;
  }catch(e){ return null; }
}
function cap(u){ return u.charAt(0).toUpperCase() + u.slice(1); }
function maskEmail(e){ const [a, d] = String(e || '').split('@'); if(!d) return ''; const u = a.length <= 2 ? a[0] + '*' : a[0] + '***' + a[a.length - 1]; return u + '@' + d; }
// Envio de e-mail via Resend. Precisa do secret RESEND_API_KEY e da var MAIL_FROM (remetente verificado).
async function sendMail(env, to, subject, html){
  const key = env.RESEND_API_KEY;
  if(!key) throw new Error('RESEND_API_KEY ausente');
  const from = env.MAIL_FROM || 'Upgrade Lab <nao-responda@upgradelab.com.br>';
  const r = await fetch('https://api.resend.com/emails', {
    method: 'POST',
    headers: { 'Authorization': 'Bearer ' + key, 'Content-Type': 'application/json' },
    body: JSON.stringify({ from, to: [to], subject, html })
  });
  if(!r.ok){ const t = await r.text().catch(() => ''); throw new Error('resend ' + r.status + ' ' + t.slice(0, 200)); }
  return true;
}

/* ---------- util ---------- */
function json(obj, status){ return new Response(JSON.stringify(obj), {status: status||200, headers:{'content-type':'application/json; charset=utf-8'}}); }
function fmt(ms){
  try{ return new Date(ms).toLocaleString('pt-BR', {timeZone:'America/Sao_Paulo', day:'2-digit', month:'2-digit', year:'numeric', hour:'2-digit', minute:'2-digit'}); }
  catch(e){ return new Date(ms).toISOString(); }
}
async function getCar(env, id){ return await env.KV.get('car:'+id, {type:'json'}); }
async function putCar(env, c){ await env.KV.put('car:'+c.id, JSON.stringify(c)); }
// Segredo por carro (v150+): 16 bytes hex, emitido uma única vez no register e exigido nas rotas de vínculo.
function newSecret(){ const b = new Uint8Array(16); crypto.getRandomValues(b); let s = ''; for(const x of b) s += ('0' + x.toString(16)).slice(-2); return s; }
// "visto por último" fica numa chave separada, pra o ping do carro nunca reescrever o cadastro.
async function putSeen(env, id, ts){ await env.KV.put('seen:'+id, String(ts)); }
async function getSeen(env, id){ const v = await env.KV.get('seen:'+id); return v ? parseInt(v) : 0; }
async function touchSeen(env, id, now){ const last = await getSeen(env, id); if(now - last >= SEEN_MIN_MS) await putSeen(env, id, now); }
// Versão do app e do Android de cada carro (só grava quando muda).
async function getVer(env, id){ return await env.KV.get('ver:'+id, {type:'json'}); }
async function touchVer(env, id, vc, sdk, au){
  if(!vc) return;
  const cur = await getVer(env, id);
  const auS = JSON.stringify(au || null);
  if(!cur || cur.vc !== vc || cur.sdk !== sdk || JSON.stringify(cur.au || null) !== auS)
    await env.KV.put('ver:'+id, JSON.stringify({vc:vc, sdk:sdk, au: au || null, at:Date.now()}));
}
// Estado de Device Owner de cada carro (reportado pelo carro a cada ping). {owner:bool, at, detail}
async function getDo(env, id){ return await env.KV.get('do:'+id, {type:'json'}); }
async function putDo(env, id, owner, detail, info){
  const o = {owner: !!owner, at: Date.now(), detail: detail || ''};
  if(info) o.info = info;                       // v172: contas/administradores que bloquearam o Device Owner
  await env.KV.put('do:'+id, JSON.stringify(o));
}
// Grava o estado de Device Owner SÓ quando muda (o carro manda isso em todo check-in; sem isso seria 1 escrita/ping).
async function touchDo(env, id, owner){
  const cur = await env.KV.get('do:'+id, {type:'json'});
  if(!cur || cur.owner !== !!owner) await putDo(env, id, owner, cur ? cur.detail : '', (cur && !owner) ? cur.info : '');
}
// Comando pendente do painel para o carro (ex.: {type:'set-do', by, at}). Entregue no ping e consumido pelo carro.
async function getCmd(env, id){
  const c = await env.KV.get('cmd:'+id, {type:'json'});
  if(!c) return null;
  if(Date.now() - (c.at || 0) > CMD_TTL_MS){ await env.KV.delete('cmd:'+id); return null; }
  return c;
}
async function putCmd(env, id, type, by){ await env.KV.put('cmd:'+id, JSON.stringify({type:type, by:by, at:Date.now()}), {expirationTtl: 1800}); }
async function delCmd(env, id){ await env.KV.delete('cmd:'+id); }

// Canal de teste: carro marcado recebe a versão de teste (app_version_test.json), sem afetar os demais.
async function getTestFlag(env, id){ return (await env.KV.get('test:'+id)) === '1'; }
async function setTestFlag(env, id, on){ if(on) await env.KV.put('test:'+id, '1'); else await env.KV.delete('test:'+id); }
async function testBuild(env){
  try{
    if(!env.FILES) return null;
    const o = await env.FILES.get('app_version_test.json');
    if(!o) return null;
    const j = JSON.parse(await o.text());
    const vc = parseInt(j.versionCode) || 0;
    if(!vc || !j.url) return null;
    return {vc: vc, url: String(j.url)};
  }catch(e){ return null; }
}

// Última versão publicada do app (lida do app_version.json no R2).
async function latestVc(env){
  try{
    if(!env.FILES) return 0;
    const o = await env.FILES.get('app_version.json');
    if(!o) return 0;
    const j = JSON.parse(await o.text());
    return parseInt(j.versionCode) || 0;
  }catch(e){ return 0; }
}

async function authUser(env, request){
  const h = request.headers.get('Authorization') || '';
  const t = h.indexOf('Bearer ') === 0 ? h.slice(7) : '';
  return await verifyToken(env.SECRET, t);
}

/* ---------- arquivos (R2) ---------- */
const MIME = {apk:'application/vnd.android.package-archive', xapk:'application/octet-stream', apks:'application/octet-stream',
  json:'application/json; charset=utf-8', png:'image/png', jpg:'image/jpeg', jpeg:'image/jpeg', webp:'image/webp', zip:'application/zip'};
function mimeFor(key){ const ext = key.split('.').pop().toLowerCase(); return MIME[ext] || 'application/octet-stream'; }
function cleanKey(k){
  k = String(k||'').replace(/^\/+/, '');
  if(!k || k.length > 900 || k.indexOf('..') >= 0 || k.indexOf('\\') >= 0) return null;
  return k;
}
function objHeaders(obj, key){
  const h = new Headers();
  h.set('Content-Type', (obj.httpMetadata && obj.httpMetadata.contentType) || mimeFor(key));
  h.set('Accept-Ranges', 'bytes');
  if(obj.httpEtag) h.set('ETag', obj.httpEtag);
  const live = key === 'catalog.json' || key === 'app_version.json' || key === 'app_version_test.json';
  h.set('Cache-Control', live ? 'no-cache' : 'public, max-age=300');
  return h;
}
async function serveR2(env, key, request){
  if(!env.FILES) return json({error:'R2 não configurado'}, 503);
  key = cleanKey(key);
  if(!key) return json({error:'not found'}, 404);
  if(request.method === 'HEAD'){
    const hd = await env.FILES.head(key);
    if(!hd) return new Response(null, {status:404});
    const h = objHeaders(hd, key); h.set('Content-Length', String(hd.size));
    return new Response(null, {headers:h});
  }
  const range = request.headers.get('Range');
  const obj = await env.FILES.get(key, range ? {range: request.headers} : {});
  if(!obj) return new Response('not found', {status:404});
  const h = objHeaders(obj, key);
  if(range && obj.range){
    const r = obj.range; let off, len;
    if('suffix' in r){ len = Math.min(r.suffix, obj.size); off = obj.size - len; }
    else { off = r.offset || 0; len = (r.length != null) ? r.length : (obj.size - off); }
    h.set('Content-Range', 'bytes ' + off + '-' + (off + len - 1) + '/' + obj.size);
    return new Response(obj.body, {status:206, headers:h});
  }
  return new Response(obj.body, {headers:h});
}

/* ---------- handler ---------- */
export default {
  async fetch(request, env){
    try {
      let res = await handle(request, env);
      // Sessão deslizante: toda resposta autenticada devolve um token renovado (12h a partir de agora).
      if(env.SECRET && request.headers.get('Authorization')){
        const u = await authUser(env, request);
        if(u){ res = new Response(res.body, res); res.headers.set('X-Token', await makeToken(env.SECRET, u)); }
      }
      return res;
    } catch(e){
      // Nunca deixa um erro inesperado (ex.: hipo do KV) virar crash bruto do worker.
      return new Response(JSON.stringify({error:'server', detail:String(e && e.message || e)}), {status:500, headers:{'content-type':'application/json; charset=utf-8'}});
    }
  }
};

async function handle(request, env){
    const url = new URL(request.url);
    const p = url.pathname;

    // app.upgradelab.com.br abre direto o app do cliente (PWA em /c).
    if(url.hostname === 'app.upgradelab.com.br' && (p === '/' || p === '/index.html')) return Response.redirect(url.origin + '/c', 302);

    // arquivos públicos (o carro baixa daqui; não exige login)
    if(request.method === 'GET' || request.method === 'HEAD'){
      if(p === '/catalog.json' || p === '/app_version.json') return serveR2(env, p.slice(1), request);
      if(p.indexOf('/f/') === 0){
        let k; try{ k = decodeURIComponent(p.slice(3)); }catch(e){ return json({error:'not found'}, 404); }
        return serveR2(env, k, request);
      }
    }

    if(!env.SECRET) return json({error:'SECRET não configurado no Worker'}, 500);

    // App do cliente (PWA em /c): login próprio, separado do painel. Ver worker/cliente.js.
    const H = {json, hmacHex, hashPw, getCar, putCar, getSeen, fmt, sendMail};
    const cres = await handleClient(request, env, p, H);
    if(cres) return cres;
    const wres = await handleCarWs(request, env, p, H);
    if(wres) return wres;
    const lres = await handleCarLink(request, env, p, H);
    if(lres) return lres;

    // painel
    if(p === '/' || p === '/index.html') return new Response(HTML, {headers:{'content-type':'text/html; charset=utf-8'}});
    // instalador WebUSB para Chery/Jaecoo/Omoda (gate pelo login da equipe é feito no cliente, via token)
    if(p === '/chery') return new Response(CHERY_HTML, {headers:{'content-type':'text/html; charset=utf-8'}});

    // --- login: primeiro acesso define a senha ---
    if(p === '/api/login' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const user = String(b.user||'').trim().toLowerCase();
      const pass = String(b.pass||'');
      if(USERS.indexOf(user) < 0 || !pass) return json({error:'invalid'}, 401);
      const rec = await env.KV.get('user:'+user, {type:'json'});
      const h = await hashPw(env.SECRET, user, pass);
      if(!rec){ await env.KV.put('user:'+user, JSON.stringify({hash:h})); }      // cadastra
      else if(rec.hash !== h){ return json({error:'invalid'}, 401); }
      const token = await makeToken(env.SECRET, user);
      return json({token: token, user: cap(user)});
    }

    // --- recuperar senha do painel: código de uso único enviado por E-MAIL (nunca aparece no painel) ---
    if(p === '/api/forgot-request' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const user = String(b.user||'').trim().toLowerCase();
      // resposta sempre "ok" para não revelar se o usuário existe
      if(USERS.indexOf(user) >= 0 && ADMIN_EMAILS[user]){
        const prev = await env.KV.get('areset:'+user, {type:'json'});
        if(!prev || Date.now() - (prev.at||0) > 10*60*1000){  // não gera código novo a cada toque
          const rnd = new Uint32Array(1); crypto.getRandomValues(rnd);
          const code = String(100000 + (rnd[0] % 900000));    // 6 dígitos
          await env.KV.put('areset:'+user, JSON.stringify({code, at: Date.now(), tries: 0}), {expirationTtl: ARESET_TTL_S});
          const html = '<div style="font-family:system-ui,Arial,sans-serif;font-size:15px;color:#0d1b17;line-height:1.5">'
            + '<p>Olá, '+cap(user)+'.</p>'
            + '<p>Seu código para redefinir a senha do Painel de Ativação da Upgrade Lab é:</p>'
            + '<p style="font-size:30px;font-weight:700;letter-spacing:5px;margin:16px 0;color:#0b7a5f">'+code+'</p>'
            + '<p>Ele vale por 24 horas e só pode ser usado uma vez. Se você não pediu isso, ignore este e-mail — sua senha continua a mesma.</p>'
            + '</div>';
          try{ await sendMail(env, ADMIN_EMAILS[user], 'Código para redefinir sua senha — Upgrade Lab', html); }
          catch(e){ await env.KV.delete('areset:'+user); return json({error:'Não consegui enviar o e-mail agora. Tente de novo em instantes.'}, 502); }
        }
      }
      return json({ok:true, hint: (USERS.indexOf(user)>=0 && ADMIN_EMAILS[user]) ? maskEmail(ADMIN_EMAILS[user]) : ''});
    }
    if(p === '/api/forgot-verify' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const user = String(b.user||'').trim().toLowerCase();
      const code = String(b.code||'').replace(/\D/g,'');
      const r = (USERS.indexOf(user)>=0) ? await env.KV.get('areset:'+user, {type:'json'}) : null;
      if(!r) return json({error:'Código inválido ou expirado. Peça um novo.'}, 400);
      if(r.code !== code){
        r.tries = (r.tries||0)+1;
        if(r.tries >= ARESET_MAX_TRIES){ await env.KV.delete('areset:'+user); return json({error:'Código errado muitas vezes. Peça um novo.'}, 400); }
        await env.KV.put('areset:'+user, JSON.stringify(r), {expirationTtl: ARESET_TTL_S});
        return json({error:'Código incorreto. Restam '+(ARESET_MAX_TRIES-r.tries)+' tentativas.'}, 400);
      }
      const exp = Date.now() + 15*60*1000;
      const body = 'ar|'+user+'|'+r.code+'|'+exp;
      return json({rt: btoa(body)+'.'+(await hmacHex(env.SECRET, body))});
    }
    if(p === '/api/forgot-set' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const pass = String(b.pass||'');
      let user=null, code=null;
      try{ const parts=String(b.rt||'').split('.'); const body=atob(parts[0]);
        if(parts.length===2 && parts[1]===await hmacHex(env.SECRET, body)){ const f=body.split('|'); if(f[0]==='ar' && Number(f[3])>Date.now()){ user=f[1]; code=f[2]; } } }catch(e){}
      if(!user) return json({error:'O tempo para trocar a senha acabou. Comece de novo.'}, 400);
      const r = await env.KV.get('areset:'+user, {type:'json'});
      if(!r || r.code!==code) return json({error:'Este código já foi usado. Peça um novo.'}, 400);
      if(pass.length < 8) return json({error:'A senha precisa ter pelo menos 8 caracteres'}, 400);
      await env.KV.put('user:'+user, JSON.stringify({hash: await hashPw(env.SECRET, user, pass)}));
      await env.KV.delete('areset:'+user);
      return json({ok:true});
    }

    // --- registro / heartbeat do carro (sem login) ---
    if(p === '/api/register' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'').trim();
      if(!id) return json({error:'id'}, 400);
      const vc = parseInt(b.vc) || 0;     // versionCode do app (v13+). Versões antigas não mandam.
      const sdk = parseInt(b.sdk) || 0;   // API do Android (29 = Android 10, 30 = 11, 34 = 14...)
      // Últimas atualizações automáticas feitas pelo carro (v14+): [{p:pacote, t:ms}]
      const au = Array.isArray(b.au) ? b.au.slice(0, 6).map(x => ({p: String(x && x.p || '').slice(0, 120), t: parseInt(x && x.t) || 0})).filter(x => x.p) : null;
      let c = await getCar(env, id);
      const now = Date.now();
      if(!c){
        // Só cria cadastro quando é o registro inicial (vindo do onboarding).
        if(b.register === true){
          try { await env.KV.delete('rej:'+id); } catch(e){}
          const grupo = GROUPS.indexOf(String(b.grupo)) >= 0 ? String(b.grupo) : 'byd_simples';
          c = {id:id, nome: (b.nome ? String(b.nome) : ('Veículo '+id)), status:'pending',
               owner:null, plan:'basico', grupo:grupo, ask: b.ask===true, wipe:false, reg:now, seen:now, log:[], allowRemove:false, allowRemoveBy:null};
          await putCar(env, c);
          await putSeen(env, id, now);
          await touchVer(env, id, vc, sdk, au);
          let sec0 = ''; if(vc >= 151){ sec0 = newSecret(); try { await env.KV.put('secret:'+id, sec0); } catch(e){} }
          return json({status:'pending', plan:'basico', grupo:grupo, wipe:false, secret: sec0});
        }
        // Cadastro ausente durante o polling = veículo foi excluído (ou RECUSADO) no painel.
        if(vc >= 178){ try { if(await env.KV.get('rej:'+id)) return json({status:'rejected'}); } catch(e){} }
        return json({status:'deleted'});
      }
      // Carro já cadastrado. As atualizações abaixo são BEST-EFFORT: se o KV estiver sem cota de
      // escrita, elas falham em silêncio e o register ainda responde o status (lido do cadastro),
      // pra o app NUNCA cair pra "Sem conexão" por causa de uma gravação.
      try { await touchSeen(env, id, now); } catch(e){}
      try { await touchVer(env, id, vc, sdk, au); } catch(e){}
      try { if(typeof b.do === 'boolean') await touchDo(env, id, b.do); } catch(e){}  // grava só quando muda
      // Comando pendente do painel (ex.: setar Device Owner), entregue uma vez.
      let cmd = null; try { cmd = await getCmd(env, id); } catch(e){}
      const out = {status:c.status, wipe: c.status==='revoked' ? !!c.wipe : false, plan: c.plan||'basico', grupo: c.grupo||'byd_simples'};
      if(cmd) out.cmd = cmd.type;
      if(c.mon === true) out.mon = true;   // câmeras ao vivo liberadas: o carro conecta no hub (/ws/car)
      // c.mon é só uma cópia do 'mon:<id>' dentro da ficha do carro, e qualquer gravação da ficha feita a partir
      // de uma cópia velha apagava ela → o carro recebia "sem monitoramento" e DESLIGAVA o próprio serviço
      // (Dolphin Mini offline com o Monitoramento ligado no app). A fonte da verdade é o 'mon:<id>'.
      else { try { const mm = await env.KV.get('mon:' + id, {type:'json'}); if(mm && (mm.on || mm.ctl)){ out.mon = true; c.mon = true; await putCar(env, c); } } catch(e){} }
      // Segredo por carro: emitido só na 1ª vez que um app v150+ registra (devolvido uma única vez).
      try { if(vc >= 151){ let sec = await env.KV.get('secret:'+id); if(!sec){ sec = newSecret(); await env.KV.put('secret:'+id, sec); out.secret = sec; } } } catch(e){}
      // Canal de teste: só este carro recebe a versão de teste.
      try {
        if(await getTestFlag(env, id)){
          const tb = await testBuild(env);
          if(tb){ out.tvc = tb.vc; out.turl = tb.url; }
        }
      } catch(e){}
      return json(out);
    }

    // --- pedido de remoção de Device Owner pelo carro (sem login) ---
    // --- v246: referências da tampa de carregamento POR MODELO (registradas no menu oculto do carro) ---
    if(p === '/api/tampa-ref'){
      const slug = (m) => String(m || '').toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '').replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 60);
      if(request.method === 'GET'){
        const k = slug(new URL(request.url).searchParams.get('modelo'));
        if(!k) return json({ref: null});
        const ref = await env.KV.get('tampa:' + k, {type: 'json'});
        const sensor = await env.KV.get('tampasensor:' + k, {type: 'json'});
        return json({ref: ref || null, sensor: sensor || null});
      }
      if(request.method === 'POST'){
        const b = await request.json().catch(() => ({}));
        const c = await getCar(env, String(b.id || ''));
        if(!c || c.status !== 'active') return json({ok: false, error: 'carro'}, 403);
        const k = slug(b.modelo);
        // sensor da tampa achado pela varredura por diferença (chave do sinal + valores fechada/aberta)
        if(b.sensor && !b.ref){
          const s = b.sensor;
          if(!k || typeof s.chave !== 'string' || s.chave.length > 120 || s.fechada == null || s.aberta == null) return json({ok: false, error: 'dados'}, 400);
          const sv = {chave: s.chave, nome: String(s.nome || '').slice(0, 120), fechada: String(s.fechada).slice(0, 80), aberta: String(s.aberta).slice(0, 80), por: c.id, em: Date.now()};
          const antesS = await env.KV.get('tampasensor:' + k);
          if(antesS) await env.KV.put('tampasensor_bak:' + k, antesS);
          await env.KV.put('tampasensor:' + k, JSON.stringify(sv));
          (c.log = c.log || []).push({acao: 'Sensor da tampa (' + sv.nome.slice(0, 50) + ') salvo para ' + String(b.modelo).slice(0, 40), by: 'carro', when: fmt(Date.now()), cls: 'a-rev'});
          await putCar(env, c);
          return json({ok: true});
        }
        const r = b.ref || {};
        if(!k || !r.fonte || !Array.isArray(r.roi) || r.roi.length !== 4 || typeof r.fechada !== 'string' || typeof r.aberta !== 'string') return json({ok: false, error: 'dados'}, 400);
        if(r.fechada.length > 200000 || r.aberta.length > 200000) return json({ok: false, error: 'grande'}, 413);
        const antes = await env.KV.get('tampa:' + k);
        if(antes) await env.KV.put('tampa_bak:' + k, antes);
        r.por = c.id; r.em = Date.now();
        await env.KV.put('tampa:' + k, JSON.stringify(r));
        (c.log = c.log || []).push({acao: 'Referência da tampa de carregamento salva para ' + String(b.modelo).slice(0, 40), by: 'carro', when: fmt(Date.now()), cls: 'a-rev'});
        await putCar(env, c);
        return json({ok: true});
      }
    }

    if(p === '/api/removal' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({allowed:false});
      if(c.allowRemove){
        c.allowRemove = false;
        const by = c.allowRemoveBy || 'sistema';
        c.allowRemoveBy = null;
        c.log.push({acao:'Device Owner removido', by:by, when:fmt(Date.now()), cls:'a-rev'});
        await putCar(env, c);
        return json({allowed:true});
      }
      return json({allowed:false});
    }

    // --- diagnóstico enviado pelo carro (sem login): queda do app, microfone, teste de pronúncia (v131) ---
    if(p === '/api/diag' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'').trim();
      if(!id) return json({ok:false}, 400);
      // Grava o diagnóstico mesmo de carro não-cadastrado (ex.: carro de teste), pra não se perder.
      const type = ['crash','mic','pronuncia','info','teste','completo'].indexOf(String(b.type)) >= 0 ? String(b.type) : 'info';
      const text = String(b.text||'').slice(0, 9000);
      if(!text) return json({ok:false});
      try {
        const cur = (await env.KV.get('diag:'+id, {type:'json'})) || [];
        const now = Date.now();
        const last = cur[0];
        // mesmo relatório repetido em menos de 1 min: não grava de novo (economiza escrita no KV)
        if(last && last.t === type && last.text === text && now - last.at < 60000) return json({ok:true, dup:true});
        cur.unshift({t:type, vc: parseInt(b.vc)||0, at: now, text: text});
        await env.KV.put('diag:'+id, JSON.stringify(cur.slice(0, 40)));   // v133: 40 (sessão de teste gera muitos)
      } catch(e){ return json({ok:false}); }
      return json({ok:true});
    }

    // --- extrator de APK: o carro envia um APK (base/split) ao R2 em partes (multipart), autenticado pelo carId.
    //     Vai para extracts/<carId>/<nome>.apk e aparece na aba "Arquivos" do painel adm p/ download. ---
    if(p === '/api/apk/start' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'').trim();
      if(!id || !(await getCar(env, id))) return json({ok:false}, 403);
      if(!env.FILES) return json({error:'R2 não configurado'}, 503);
      const name = String(b.name||'app.apk').replace(/[^A-Za-z0-9._-]/g,'_').slice(0,120);
      const key = 'extracts/'+id+'/'+name;
      const mpu = await env.FILES.createMultipartUpload(key, {httpMetadata:{contentType:'application/vnd.android.package-archive'}});
      return json({ok:true, uploadId: mpu.uploadId, key: key});
    }
    if(p === '/api/apk/part' && request.method === 'PUT'){
      const u = new URL(request.url); const id = String(u.searchParams.get('car')||'').trim();
      if(!id || !(await getCar(env, id))) return json({ok:false}, 403);
      const key = u.searchParams.get('key'); const uploadId = u.searchParams.get('uploadId'); const n = parseInt(u.searchParams.get('n'));
      if(!key || !uploadId || !(n>0) || String(key).indexOf('extracts/'+id+'/') !== 0) return json({ok:false}, 400);
      const mpu = env.FILES.resumeMultipartUpload(key, uploadId);
      const part = await mpu.uploadPart(n, request.body);
      return json({ok:true, part: {partNumber: part.partNumber, etag: part.etag}});
    }
    if(p === '/api/apk/done' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'').trim();
      if(!id || !(await getCar(env, id))) return json({ok:false}, 403);
      const key = String(b.key||''); if(key.indexOf('extracts/'+id+'/') !== 0) return json({ok:false}, 400);
      try {
        const mpu = env.FILES.resumeMultipartUpload(key, String(b.uploadId));
        const obj = await mpu.complete(Array.isArray(b.parts) ? b.parts : []);
        return json({ok:true, key: key, size: obj.size});
      } catch(e){ return json({ok:false, error: String(e && e.message || e)}, 500); }
    }

    // --- posição do veículo ao vivo (reportada pelo carro, sem login) ---
    if(p === '/api/pos' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'').trim();
      if(!id) return json({ok:false}, 400);
      const c = await getCar(env, id);
      if(!c) return json({ok:false});
      const lat = Number(b.lat), lng = Number(b.lng);
      if(!isFinite(lat) || !isFinite(lng)) return json({ok:false});
      try {
        await env.KV.put('pos:'+id, JSON.stringify({lat:lat, lng:lng, acc:Number(b.acc)||0, spd:Number(b.spd)||0, fix:parseInt(b.fix)||0, at: Date.now()}), {expirationTtl: 86400});
      } catch(e){ return json({ok:false}); }
      return json({ok:true, tripMode: (c.tripMode === 'acc' ? 'acc' : 'move')});
    }

    // --- percurso fechado, reportado pelo carro (histórico de deslocamentos, sem login) ---
    if(p === '/api/trip' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'').trim();
      if(!id) return json({ok:false}, 400);
      const c = await getCar(env, id);
      if(!c) return json({ok:false});
      const tid = parseInt(b.tid)||parseInt(b.start)||Date.now();
      // normaliza/limita a rota (teto de pontos, coordenadas válidas)
      let pts = Array.isArray(b.pts) ? b.pts : [];
      if(pts.length > 600) pts = pts.filter((_,i)=> i % Math.ceil(pts.length/600) === 0);
      const trip = {
        tid: tid, start: parseInt(b.start)||tid, end: parseInt(b.end)||tid,
        km: (b.km!=null && isFinite(b.km)) ? Number(b.km) : null,
        distKm: (b.distKm!=null && isFinite(b.distKm)) ? Number(b.distKm) : null,
        socUsed: (b.socUsed!=null && isFinite(b.socUsed)) ? Number(b.socUsed) : null,
        kwh: (b.kwh!=null && isFinite(b.kwh)) ? Number(b.kwh) : null,
        mode: (b.mode === 'acc' ? 'acc' : (b.mode === 'move' ? 'move' : null)),   // modo em que foi gravado
        pts: pts
      };
      try {
        const arr = (await env.KV.get('trips:'+id, {type:'json'})) || [];
        const i = arr.findIndex(x => x.tid === tid && (x.mode||'move') === (trip.mode||'move'));   // reenvio do buffer: não duplica (v169: por modo)
        if(i >= 0) arr[i] = trip; else arr.unshift(trip);
        arr.sort((a,b)=> (b.start||0) - (a.start||0));
        // Retenção POR CARRO (chave trips:<id>): últimos 7 dias de calendário (UTC-3, horário do Brasil)
        // E no máximo 100 percursos — o que bater primeiro. Ao virar o 8º dia, o dia mais antigo sai inteiro.
        const dayKey = (ms) => Math.floor((ms - 3*3600000) / 86400000);
        const hoje = dayKey(Date.now());
        let corte = arr.filter(t => (hoje - dayKey(t.start || 0)) <= 6);   // hoje + 6 dias anteriores
        if(corte.length > 100) corte = corte.slice(0, 100);                // teto de segurança
        await env.KV.put('trips:'+id, JSON.stringify(corte), {expirationTtl: 15552000}); // 180 dias
      } catch(e){ return json({ok:false}); }
      return json({ok:true});
    }

    // --- resultado de um comando, reportado pelo carro (sem login) ---
    if(p === '/api/cmd-result' && request.method === 'POST'){
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'').trim();
      const c = await getCar(env, id);
      if(!c) return json({ok:false});
      const type = String(b.type||'');
      const ok = b.ok === true;
      const detail = String(b.detail||'').slice(0, 400);
      const info = String(b.info||'').slice(0, 3000);
      if(typeof b.do === 'boolean') await putDo(env, id, b.do, detail, b.do ? '' : info);
      await delCmd(env, id);
      if(type === 'set-do'){
        c.log.push({acao: ok ? 'Device Owner definido' : ('Falha ao setar Device Owner' + (detail?(': '+detail):'')),
                    by: 'carro', when: fmt(Date.now()), cls: ok ? 'a-act' : 'a-rev'});
        await putCar(env, c);
      } else if(type === 'remove-do'){
        c.log.push({acao: ok ? 'Device Owner removido' : ('Falha ao remover Device Owner' + (detail?(': '+detail):'')),
                    by: 'carro', when: fmt(Date.now()), cls: ok ? 'a-rev' : 'a-react'});
        await putCar(env, c);
      } else if(type === 'enable-autostart'){
        c.log.push({acao: ok ? 'Início automático reativado' : ('Falha ao reativar início automático' + (detail?(': '+detail):'')),
                    by: 'carro', when: fmt(Date.now()), cls: ok ? 'a-act' : 'a-rev'});
        await putCar(env, c);
      }
      return json({ok:true});
    }

    // --- endpoints do painel (exigem login) ---
    const user = await authUser(env, request);
    { const mres = await handleMonitorStaff(request, env, p, user, H); if(mres) return mres; }

    // --- trocar a própria senha (logado) ---
    if(p === '/api/change-pass' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const lu = String(user).toLowerCase();
      const b = await request.json().catch(()=>({}));
      const cur = String(b.cur||''), nw = String(b.new||'');
      if(nw.length < 8) return json({error:'A nova senha precisa ter pelo menos 8 caracteres'}, 400);
      const rec = await env.KV.get('user:'+lu, {type:'json'});
      if(!rec || rec.hash !== await hashPw(env.SECRET, lu, cur)) return json({error:'Senha atual incorreta'}, 401);
      await env.KV.put('user:'+lu, JSON.stringify({hash: await hashPw(env.SECRET, lu, nw)}));
      return json({ok:true});
    }

    // v176: ACESSO REMOTO — o admin troca o código de uso único (gerado pelo cliente) por uma sessão
    if(p === '/api/remote/start' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(() => ({}));
      const code = String(b.code || '').replace(/\D/g, '');
      const rc = code.length === 6 ? await env.KV.get('rcode:' + code, {type:'json'}) : null;
      if(!rc) return json({error:'Código inválido ou expirado. Peça um código novo ao cliente.'}, 404);
      await env.KV.delete('rcode:' + code); await env.KV.delete('rcar:' + rc.car);     // uso único
      const rnd = new Uint8Array(9); crypto.getRandomValues(rnd);
      const sid = [...rnd].map(x => x.toString(16).padStart(2, '0')).join('');
      await env.KV.put('rsess:' + sid, JSON.stringify({car: rc.car, admin: user, at: Date.now()}), {expirationTtl: 3600});
      const car = await getCar(env, rc.car).catch(() => null);
      return json({sid, car: rc.car, name: (car && (car.name || car.model)) || rc.car});
    }
    if(p === '/api/remote/ws'){
      if(!env.CAR_HUB) return json({error:'hub indisponível'}, 503);
      if(request.headers.get('Upgrade') !== 'websocket') return json({error:'websocket'}, 426);
      const adm = await verifyToken(env.SECRET, url.searchParams.get('t') || '');
      const ss = await env.KV.get('rsess:' + String(url.searchParams.get('sid') || ''), {type:'json'});
      if(!adm || !ss || ss.admin !== adm) return json({error:'unauth'}, 401);
      const nome = String(adm).charAt(0).toUpperCase() + String(adm).slice(1);
      const hdr = new Headers(request.headers);
      hdr.set('X-Role', 'viewer'); hdr.set('X-Viewer', 'adm~' + String(url.searchParams.get('sid')).slice(0, 18)); hdr.set('X-Cam', '0'); hdr.set('X-Ctl', '0');
      hdr.set('X-Remote', '1'); hdr.set('X-Admin', nome);
      return env.CAR_HUB.get(env.CAR_HUB.idFromName(ss.car)).fetch(new Request(request.url, {headers: hdr}));
    }

    if(p === '/api/diag' && request.method === 'GET'){
      if(!user) return json({error:'unauth'}, 401);
      const id = String(url.searchParams.get('id')||'');
      const items = ((await env.KV.get('diag:'+id, {type:'json'})) || []).map(x => ({t:x.t, vc:x.vc, when: fmt(x.at), text:x.text}));
      return json({items: items});
    }
    if(p === '/api/pos' && request.method === 'GET'){
      if(!user) return json({error:'unauth'}, 401);
      const id = String(url.searchParams.get('id')||'');
      const pos = await env.KV.get('pos:'+id, {type:'json'});
      return json({pos: pos || null});
    }
    if(p === '/api/diag-clear' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      await env.KV.delete('diag:'+String(b.id||''));
      return json({ok:true});
    }

    // v245: carregamento em 2 fases. /api/cars?lite=1 lê SÓ o cadastro (car:*) de cada carro — 1 leitura por carro
    // em vez de 6 — e responde rápido (aprovar/revogar já funciona). Os extras (visto, versão, Device Owner,
    // comando pendente, canal de teste) vêm depois por /api/cars-extra, em lotes, e o painel vai preenchendo.
    if(p === '/api/cars-extra' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const ids = (Array.isArray(b.ids) ? b.ids : []).map(x => String(x||'').trim()).filter(Boolean).slice(0, 60);
      const out = {};
      await Promise.all(ids.map(async (id) => {
        const [sv, ver, doSt, cmd, testOn] = await Promise.all([
          getSeen(env, id), getVer(env, id), getDo(env, id), getCmd(env, id), getTestFlag(env, id)
        ]);
        out[id] = {
          seenTs: sv || 0, seen: sv ? fmt(sv) : null,
          vc: ver ? ver.vc : 0, sdk: ver ? ver.sdk : 0,
          au: ver && Array.isArray(ver.au) ? ver.au.map(x => ({p:x.p, when: fmt(x.t)})) : null,
          deviceOwner: doSt ? !!doSt.owner : null, doWhen: doSt ? fmt(doSt.at) : null, doDetail: doSt ? (doSt.detail||'') : '', doInfo: doSt ? (doSt.info||'') : '',
          cmdPending: cmd ? cmd.type : null, test: testOn
        };
      }));
      return json({extra: out});
    }

    if(p === '/api/cars' && request.method === 'GET'){
      if(!user) return json({error:'unauth'}, 401);
      // KV.list devolve no máximo 1000 chaves por chamada: segue o cursor para a frota poder passar de 1000.
      const list = {keys: []};
      { let cur; do { const r = await env.KV.list({prefix:'car:', cursor: cur}); list.keys.push(...r.keys); cur = r.list_complete ? null : r.cursor; } while(cur); }
      if(url.searchParams.get('lite') === '1'){
        const base = (await Promise.all(list.keys.map(async (k) => {
          const c = await env.KV.get(k.name, {type:'json'});
          if(!c) return null;
          return {
            id:c.id, nome:c.nome, status:c.status, owner:c.owner, plan: c.plan||'basico', grupo: c.grupo||'byd_simples', ask: !!c.ask, wipe:!!c.wipe,
            reg: fmt(c.reg), regTs: Number(c.reg)||0, seen: fmt(c.seen || c.reg), seenTs: Number(c.seen || c.reg)||0, log: c.log||[], allowRemove: !!c.allowRemove
          };
        }))).filter(Boolean);
        const tb0 = await testBuild(env);
        return json({cars: base, lite: true, me: cap(user), latest: await latestVc(env), testLatest: tb0 ? tb0.vc : 0, files: FILE_ADMINS.indexOf(user) >= 0});
      }
      // Monta cada carro EM PARALELO (Promise.all) em vez de em fila — e as 5 leituras extras de cada
      // carro também em paralelo. Mesma quantidade de leituras, mas o tempo cai de minutos p/ segundos.
      const cars = (await Promise.all(list.keys.map(async (k) => {
        const c = await env.KV.get(k.name, {type:'json'});
        if(!c) return null;
        const [sv, ver, doSt, cmd, testOn] = await Promise.all([
          getSeen(env, c.id), getVer(env, c.id), getDo(env, c.id), getCmd(env, c.id), getTestFlag(env, c.id)
        ]);
        return {
          id:c.id, nome:c.nome, status:c.status, owner:c.owner, plan: c.plan||'basico', grupo: c.grupo||'byd_simples', ask: !!c.ask, wipe:!!c.wipe,
          reg: fmt(c.reg), seen: fmt(sv || c.seen || c.reg), log: c.log||[], allowRemove: !!c.allowRemove,
          vc: ver ? ver.vc : 0, sdk: ver ? ver.sdk : 0,
          au: ver && Array.isArray(ver.au) ? ver.au.map(x => ({p:x.p, when: fmt(x.t)})) : null,
          deviceOwner: doSt ? !!doSt.owner : null, doWhen: doSt ? fmt(doSt.at) : null, doDetail: doSt ? (doSt.detail||'') : '', doInfo: doSt ? (doSt.info||'') : '',
          cmdPending: cmd ? cmd.type : null, test: testOn
        };
      }))).filter(Boolean);
      const tb = await testBuild(env);
      return json({cars: cars, me: cap(user), latest: await latestVc(env), testLatest: tb ? tb.vc : 0, files: FILE_ADMINS.indexOf(user) >= 0});
    }

    if(p === '/api/approve' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({error:'not found'}, 404);
      const who = cap(user);
      const plan = PLANS.indexOf(String(b.plan)) >= 0 ? String(b.plan) : (c.plan || 'basico');
      const grupo = GROUPS.indexOf(String(b.grupo)) >= 0 ? String(b.grupo) : (c.grupo || 'byd_simples');
      const planChanged = c.status === 'active' && (c.plan||'basico') !== plan;
      const grupoChanged = c.status === 'active' && (c.grupo||'byd_simples') !== grupo;
      if(c.status !== 'active'){
        if(!c.owner){ c.owner = who; c.log.push({acao:'Ativado · '+planLabel(plan)+' · '+grupoLabel(grupo), by:who, when:fmt(Date.now()), cls:'a-act'}); }
        else { c.log.push({acao:'Reativado · '+planLabel(plan)+' · '+grupoLabel(grupo), by:who, when:fmt(Date.now()), cls:'a-react'}); }
      } else if(planChanged || grupoChanged){
        c.log.push({acao:'Alterado p/ '+planLabel(plan)+' · '+grupoLabel(grupo), by:who, when:fmt(Date.now()), cls:'a-react'});
      }
      c.status = 'active'; c.wipe = false; c.plan = plan; c.grupo = grupo;
      await putCar(env, c);
      return json({ok:true});
    }

    if(p === '/api/delete' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'');
      const c = await getCar(env, id);
      if(!c) return json({error:'not found'}, 404);
      await env.KV.delete('car:'+id);
      return json({ok:true});
    }

    // v178: RECUSAR um carro pendente — some da lista e o carro mostra "acesso recusado"
    if(p === '/api/reject' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const id = String(b.id||'');
      const c = await getCar(env, id);
      if(!c) return json({error:'not found'}, 404);
      await env.KV.put('rej:'+id, JSON.stringify({by: cap(user), at: Date.now(), nome: c.nome||''}), {expirationTtl: 7*86400});
      await env.KV.delete('car:'+id);
      return json({ok:true});
    }

    if(p === '/api/revoke' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({error:'not found'}, 404);
      const wipe = !!b.wipe; const who = cap(user);
      c.status = 'revoked'; c.wipe = wipe;
      c.log.push({acao: wipe?'Revogado (apps apagados)':'Revogado', by:who, when:fmt(Date.now()), cls:'a-rev'});
      await putCar(env, c);
      return json({ok:true});
    }

    if(p === '/api/set-test' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({error:'not found'}, 404);
      const on = b.on === true;
      await setTestFlag(env, c.id, on);
      c.log.push({acao: on ? 'Canal de teste ativado' : 'Canal de teste desativado', by:cap(user), when:fmt(Date.now()), cls:'a-react'});
      await putCar(env, c);
      return json({ok:true});
    }

    if(p === '/api/set-do' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({error:'not found'}, 404);
      await putCmd(env, c.id, 'set-do', cap(user));
      c.log.push({acao:'Device Owner solicitado', by:cap(user), when:fmt(Date.now()), cls:'a-react'});
      await putCar(env, c);
      return json({ok:true});
    }
    // Remoção do Device Owner iniciada pelo painel (o carro se auto-remove via clearDeviceOwnerApp).
    if(p === '/api/remove-do' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({error:'not found'}, 404);
      await putCmd(env, c.id, 'remove-do', cap(user));
      c.log.push({acao:'Remoção de Device Owner solicitada', by:cap(user), when:fmt(Date.now()), cls:'a-react'});
      await putCar(env, c);
      return json({ok:true});
    }

    if(p === '/api/enable-autostart' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({error:'not found'}, 404);
      await putCmd(env, c.id, 'enable-autostart', cap(user));
      c.log.push({acao:'Início automático solicitado', by:cap(user), when:fmt(Date.now()), cls:'a-react'});
      await putCar(env, c);
      return json({ok:true});
    }

    if(p === '/api/allow-removal' && request.method === 'POST'){
      if(!user) return json({error:'unauth'}, 401);
      const b = await request.json().catch(()=>({}));
      const c = await getCar(env, String(b.id||''));
      if(!c) return json({error:'not found'}, 404);
      c.allowRemove = true; c.allowRemoveBy = cap(user);
      c.log.push({acao:'Remoção de DO autorizada', by:cap(user), when:fmt(Date.now()), cls:'a-react'});
      await putCar(env, c);
      return json({ok:true});
    }

    // --- arquivos no R2 (só FILE_ADMINS) ---
    if(p.indexOf('/api/files') === 0 || p === '/api/catalog'){
      if(!user) return json({error:'unauth'}, 401);
      if(FILE_ADMINS.indexOf(user) < 0) return json({error:'forbidden'}, 403);
      if(!env.FILES) return json({error:'R2 não configurado'}, 503);

      if(p === '/api/files' && request.method === 'GET'){
        const out = []; let cursor; let n = 0;
        do{
          const r = await env.FILES.list({cursor: cursor, limit: 1000});
          for(const o of r.objects) out.push({key:o.key, size:o.size, uploaded: fmt(o.uploaded.getTime())});
          cursor = r.truncated ? r.cursor : undefined; n++;
        }while(cursor && n < 10);
        out.sort(function(a,b){ return a.key < b.key ? -1 : 1; });
        return json({files: out});
      }
      // Catálogo da loja (catalog.json no R2), editado pela aba "Loja".
      if(p === '/api/catalog' && request.method === 'GET'){
        const o = await env.FILES.get('catalog.json');
        if(!o) return json({catalog:{apps:[]}, etag:null});
        let cat; try{ cat = JSON.parse(await o.text()); }catch(e){ return json({error:'catalog.json inválido no R2'}, 500); }
        return json({catalog: cat, etag: o.httpEtag});
      }
      if(p === '/api/catalog' && request.method === 'PUT'){
        const b = await request.json().catch(()=>null);
        if(!b || !b.catalog || !Array.isArray(b.catalog.apps)) return json({error:'catálogo inválido'}, 400);
        const seen = {};
        for(const a of b.catalog.apps){
          if(!a || !String(a.name||'').trim() || !String(a.package||'').trim() || !String(a.url||'').trim()) return json({error:'todo app precisa de nome, pacote e APK'}, 400);
          if(seen[a.package]) return json({error:'pacote repetido: '+a.package}, 400);
          seen[a.package] = 1;
        }
        const text = JSON.stringify(b.catalog, null, 2);
        if(text.length > 1000000) return json({error:'catálogo grande demais'}, 400);
        const cur = await env.FILES.get('catalog.json');
        if(cur){
          if(b.etag && cur.httpEtag !== b.etag) return json({error:'conflict'}, 409);   // alguém salvou antes
          await env.FILES.put('backups/catalog-' + new Date().toISOString().replace(/[:.]/g,'-') + '-' + user + '.json', await cur.text(),
            {httpMetadata:{contentType:'application/json; charset=utf-8'}});
        }
        const o = await env.FILES.put('catalog.json', text, {httpMetadata:{contentType:'application/json; charset=utf-8'}});
        return json({ok:true, etag: o.httpEtag});
      }
      if(p === '/api/files/delete' && request.method === 'POST'){
        const b = await request.json().catch(()=>({}));
        const key = cleanKey(b.key);
        if(!key) return json({error:'key'}, 400);
        await env.FILES.delete(key);
        return json({ok:true});
      }
      // Upload em partes (multipart) — permite arquivos de vários GB pelo navegador.
      if(p === '/api/files/mpu/start' && request.method === 'POST'){
        const b = await request.json().catch(()=>({}));
        const key = cleanKey(b.key);
        if(!key) return json({error:'key'}, 400);
        const mpu = await env.FILES.createMultipartUpload(key, {httpMetadata:{contentType: mimeFor(key)}});
        return json({uploadId: mpu.uploadId, key: key});
      }
      if(p === '/api/files/mpu/part' && request.method === 'PUT'){
        const key = cleanKey(url.searchParams.get('key'));
        const uploadId = url.searchParams.get('uploadId') || '';
        const n = parseInt(url.searchParams.get('n')) || 0;
        if(!key || !uploadId || n < 1 || !request.body) return json({error:'params'}, 400);
        const mpu = env.FILES.resumeMultipartUpload(key, uploadId);
        const part = await mpu.uploadPart(n, request.body);
        return json({partNumber: part.partNumber, etag: part.etag});
      }
      if(p === '/api/files/mpu/complete' && request.method === 'POST'){
        const b = await request.json().catch(()=>({}));
        const key = cleanKey(b.key);
        if(!key || !b.uploadId || !Array.isArray(b.parts)) return json({error:'params'}, 400);
        const mpu = env.FILES.resumeMultipartUpload(key, String(b.uploadId));
        const obj = await mpu.complete(b.parts);
        return json({ok:true, key: obj.key, size: obj.size});
      }
      if(p === '/api/files/mpu/abort' && request.method === 'POST'){
        const b = await request.json().catch(()=>({}));
        const key = cleanKey(b.key);
        if(key && b.uploadId){ try{ await env.FILES.resumeMultipartUpload(key, String(b.uploadId)).abort(); }catch(e){} }
        return json({ok:true});
      }
    }

    return json({error:'not found'}, 404);
}

/* ======================================================================= */
/*  PAINEL (HTML) — mesma tela aprovada, agora ligada à API                */
/* ======================================================================= */
const HTML = `<!DOCTYPE html>
<html lang="pt-BR"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Upgrade Lab — Painel de Ativação</title>
<style>
:root{--bg:#0a0c10;--bg2:#0e1117;--surface:#141922;--surface2:#1a2029;--border:#232b38;--border2:#2d3747;--text:#e8ecf3;--muted:#8793a6;--faint:#5b6577;--accent:#2bb0a6;--amber:#f5a623;--amber-bg:#3a2d0f;--green:#27c08a;--green-bg:#0f2e23;--red:#ef5350;--red-bg:#331717;--shadow:0 10px 30px rgba(0,0,0,.45)}
*{box-sizing:border-box}html,body{margin:0;padding:0}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,Helvetica,Arial,sans-serif;background:radial-gradient(1200px 600px at 80% -10%,#121a24 0%,var(--bg) 55%) fixed,var(--bg);color:var(--text);min-height:100vh;-webkit-font-smoothing:antialiased}
.wrap{max-width:1040px;margin:0 auto;padding:20px 16px 60px}
.topbar{display:flex;align-items:center;gap:12px;padding:6px 2px 18px}
.logo{display:flex;align-items:center;gap:10px}
.logo .mark{width:38px;height:38px;border-radius:10px;background:linear-gradient(145deg,var(--accent),#146b64);display:flex;align-items:center;justify-content:center;box-shadow:var(--shadow)}
.logo .mark svg{width:20px;height:20px}
.logo h1{font-size:15px;line-height:1;margin:0;font-weight:700;letter-spacing:.3px}
.logo span{display:block;font-size:11px;color:var(--muted);margin-top:3px;font-weight:500}
.spacer{flex:1}
.userbox{display:flex;align-items:center;gap:9px}
.userbox .av{width:28px;height:28px;border-radius:50%;display:flex;align-items:center;justify-content:center;font-size:12px;font-weight:700;color:#04201d}
.userbox .nm{font-size:13px;font-weight:650}
.btn-ghost{background:transparent;border:1px solid var(--border2);color:var(--muted);padding:8px 12px;border-radius:9px;font-size:12.5px;cursor:pointer;font-weight:600;white-space:nowrap}
.btn-ghost:hover{color:var(--text);border-color:#3a4658}
.stats{display:grid;grid-template-columns:repeat(5,1fr);gap:12px;margin-bottom:22px}
.stat{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:14px 16px}
.stat .n{font-size:26px;font-weight:750;letter-spacing:-.5px}
.stat .l{font-size:12px;color:var(--muted);margin-top:2px;font-weight:600}
.stat.pend .n{color:var(--amber)}.stat.act .n{color:var(--green)}.stat.rev .n{color:var(--red)}.stat.old .n{color:var(--amber)}.stat.old.ok .n{color:var(--green)}
.toolbar{display:flex;gap:10px;align-items:center;margin-bottom:14px;flex-wrap:wrap}
.search{flex:1;min-width:170px;position:relative}
.search input{width:100%;background:var(--surface);border:1px solid var(--border);color:var(--text);padding:11px 12px 11px 36px;border-radius:10px;font-size:14px}
.search input::placeholder{color:var(--faint)}
.search svg{position:absolute;left:11px;top:11px;width:16px;height:16px;opacity:.5}
.filters{display:flex;gap:6px;flex-wrap:wrap}
.chip{background:var(--surface);border:1px solid var(--border);color:var(--muted);padding:9px 13px;border-radius:999px;font-size:12.5px;cursor:pointer;font-weight:600;white-space:nowrap}
.chip.on{background:var(--accent);border-color:var(--accent);color:#04201d}
.sec-title{font-size:12.5px;text-transform:uppercase;letter-spacing:.8px;color:var(--faint);margin:22px 2px 10px;font-weight:700}
.list{display:flex;flex-direction:column;gap:10px}
.car{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:14px 16px;display:flex;align-items:center;gap:14px;cursor:pointer;transition:border-color .15s}
.car:hover{border-color:var(--border2)}.car.pending{border-color:#4a3c12}.car.pending:hover{border-color:#6a5618}
.car .ico{width:42px;height:42px;border-radius:11px;background:var(--surface2);display:flex;align-items:center;justify-content:center;flex-shrink:0;border:1px solid var(--border)}
.car .ico svg{width:21px;height:21px;opacity:.85}
.car .info{flex:1;min-width:0}
.car .name{font-weight:650;font-size:14.5px;display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.car .meta{font-size:12px;color:var(--muted);margin-top:5px;display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.car .meta code{font-family:ui-monospace,SFMono-Regular,Menlo,monospace;color:var(--text);background:var(--bg2);padding:1px 6px;border-radius:5px;font-size:11.5px;border:1px solid var(--border)}
.sep{color:var(--faint)}.wiped{color:var(--red);font-weight:600}
.badge{font-size:11px;font-weight:700;padding:3px 9px;border-radius:999px;letter-spacing:.2px}
.badge.pending{color:var(--amber);background:var(--amber-bg)}.badge.active{color:var(--green);background:var(--green-bg)}.badge.revoked{color:var(--red);background:var(--red-bg)}
.resp{font-size:11px;font-weight:650;padding:2px 9px 2px 7px;border-radius:999px;display:inline-flex;align-items:center;gap:5px}
.resp .dot{width:6px;height:6px;border-radius:50%}
.actions{display:flex;gap:8px;flex-shrink:0}
.btn{border:none;padding:9px 15px;border-radius:9px;font-size:13px;font-weight:700;cursor:pointer;white-space:nowrap}
.btn-approve{background:var(--green);color:#042016}.btn-approve:hover{background:#2fd79a}
.btn-revoke{background:transparent;border:1px solid var(--red);color:var(--red)}.btn-revoke:hover{background:var(--red-bg)}
.btn-reapprove{background:var(--accent);color:#04201d}
.planbtn{flex:1;background:var(--bg2);border:1px solid var(--border);color:var(--muted);padding:10px;border-radius:10px;font-size:12.5px;font-weight:700;cursor:pointer}
.planbtn.on{background:var(--accent);border-color:var(--accent);color:#04201d}
.pbadge{font-size:10.5px;font-weight:700;padding:3px 8px;border-radius:999px;letter-spacing:.2px}
.empty{color:var(--faint);font-size:13px;padding:18px;text-align:center;border:1px dashed var(--border2);border-radius:12px}
#toast{position:fixed;left:50%;bottom:26px;transform:translateX(-50%) translateY(20px);background:var(--surface2);border:1px solid var(--border2);color:var(--text);padding:12px 18px;border-radius:11px;font-size:13.5px;font-weight:600;opacity:0;pointer-events:none;transition:.25s;box-shadow:var(--shadow);z-index:200;max-width:88vw;text-align:center}
#toast.show{opacity:1;transform:translateX(-50%) translateY(0)}
.modal-ov{position:fixed;inset:0;background:rgba(0,0,0,.62);display:flex;align-items:flex-start;justify-content:center;z-index:120;padding:20px;overflow-y:auto;-webkit-overflow-scrolling:touch}
#rm-box:fullscreen{background:#000;display:flex;flex-direction:column;justify-content:center;padding:10px;box-sizing:border-box}
#rm-box:fullscreen>div:first-child{flex:1;min-height:0;display:flex;align-items:center;justify-content:center}
#rm-box:fullscreen #rm-v{max-height:100%;max-width:100%;height:100%}
.modal{width:100%;max-width:420px;background:var(--surface);border:1px solid var(--border2);border-radius:17px;padding:22px;box-shadow:var(--shadow)}
.modal.wide{max-width:720px}
.modal .mtop{display:flex;gap:11px;align-items:flex-start;margin-bottom:14px}
.modal .warn{width:38px;height:38px;border-radius:10px;background:var(--red-bg);display:flex;align-items:center;justify-content:center;flex-shrink:0}
.modal .warn svg{width:20px;height:20px;stroke:var(--red)}
.modal h3{margin:0 0 3px;font-size:16.5px}.modal .sub{margin:0;color:var(--muted);font-size:12.5px}
.modal-x{background:transparent;border:none;color:var(--muted);font-size:15px;cursor:pointer;line-height:1;padding:4px}
.resp-warn{display:none;background:var(--amber-bg);border:1px solid #5a470f;color:#f2c25b;font-size:12.5px;line-height:1.45;padding:10px 12px;border-radius:10px;margin-bottom:14px}
.opt{display:block;width:100%;text-align:left;background:var(--bg2);border:1px solid var(--border);border-radius:12px;padding:13px 15px;margin-bottom:10px;cursor:pointer;color:var(--text)}
.opt:hover{border-color:var(--accent)}.opt.danger:hover{border-color:var(--red)}
.opt-t{display:block;font-weight:700;font-size:14px}.opt.danger .opt-t{color:var(--red)}
.opt-d{display:block;font-size:12px;color:var(--muted);margin-top:4px;line-height:1.45}
.modal-cancel{width:100%;background:transparent;border:none;color:var(--muted);padding:11px;font-size:13px;font-weight:600;cursor:pointer;margin-top:2px}
.modal-cancel:hover{color:var(--text)}
.logrow{display:flex;gap:9px;align-items:baseline;padding:10px 0;border-bottom:1px solid var(--border)}
.logrow:last-child{border-bottom:none}
.logact{font-weight:700;font-size:12px;padding:2px 8px;border-radius:6px;white-space:nowrap}
.logact.a-act{color:var(--green);background:var(--green-bg)}.logact.a-rev{color:var(--red);background:var(--red-bg)}.logact.a-react{color:var(--accent);background:#0f2b29}
.logby{font-size:12.5px;color:var(--muted);flex:1}.logwhen{font-size:11.5px;color:var(--faint);white-space:nowrap}
.frow{display:flex;gap:10px;align-items:center;padding:10px 0;border-bottom:1px solid var(--border)}
.frow:last-child{border-bottom:none}
.frow .fk{flex:1;min-width:0;font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:12.5px;word-break:break-all}
.frow .fs{font-size:11.5px;color:var(--faint);white-space:nowrap}
.fbtn{background:var(--bg2);border:1px solid var(--border);color:var(--muted);padding:6px 10px;border-radius:8px;font-size:12px;font-weight:600;cursor:pointer;white-space:nowrap}
.fbtn:hover{color:var(--text)}.fbtn.del:hover{color:var(--red);border-color:var(--red)}
.ftabs{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:12px}
.ftabs .chip .ct{opacity:.7;font-weight:700;margin-left:4px}
.fgrp{font-size:12px;letter-spacing:.2px;color:var(--accent);font-weight:700;margin:14px 0 2px}
.fnote{background:var(--bg2);border:1px solid var(--border);border-radius:12px;padding:12px 14px;margin-bottom:14px;font-size:12.5px;color:var(--muted);line-height:1.5}
.crow{display:flex;gap:10px;align-items:center;padding:10px 0;border-bottom:1px solid var(--border)}
.crow:last-child{border-bottom:none}
.crow img,.cicon{width:36px;height:36px;border-radius:9px;background:var(--surface2);border:1px solid var(--border);object-fit:contain;flex-shrink:0}
.crow .cn{flex:1;min-width:0}.crow .cn b{font-size:14px}.crow .cn div{font-size:11.5px;color:var(--faint);margin-top:3px;display:flex;gap:6px;flex-wrap:wrap;align-items:center}
.cf label{display:block;font-size:12px;color:var(--muted);margin:12px 0 5px;font-weight:600}
.cf input[type=text],.cf textarea,.cf select{width:100%;background:var(--bg2);border:1px solid var(--border);color:var(--text);padding:10px 11px;border-radius:9px;font-size:13.5px;font-family:inherit}
.cf textarea{min-height:110px;resize:vertical}
.cf .hint{font-size:11.5px;color:var(--faint);margin-top:4px}
.cf .row2{display:flex;gap:10px;flex-wrap:wrap}.cf .row2>div{flex:1;min-width:180px}
.cf .chk{display:inline-flex;align-items:center;gap:6px;margin:0 14px 6px 0;font-size:13px;color:var(--text);font-weight:500}
.cf .box{background:var(--bg2);border:1px solid var(--border);border-radius:11px;padding:12px;margin-top:4px}
.upbox{background:var(--bg2);border:1px dashed var(--border2);border-radius:12px;padding:14px;margin-bottom:14px}
.upbox select,.upbox input[type=text]{background:var(--surface);border:1px solid var(--border);color:var(--text);padding:9px 10px;border-radius:9px;font-size:13px}
.bar{height:8px;background:var(--surface2);border-radius:99px;overflow:hidden;margin-top:10px;display:none}
.bar div{height:100%;width:0;background:var(--accent);transition:width .2s}
#login{position:fixed;inset:0;background:var(--bg);display:flex;align-items:center;justify-content:center;z-index:150;padding:20px}
.card-login{width:100%;max-width:360px;background:var(--surface);border:1px solid var(--border);border-radius:18px;padding:30px 26px;box-shadow:var(--shadow)}
.card-login .mark{width:52px;height:52px;border-radius:14px;margin:0 auto 16px;background:linear-gradient(145deg,var(--accent),#146b64);display:flex;align-items:center;justify-content:center}
.card-login .mark svg{width:27px;height:27px}
.card-login h2{text-align:center;margin:0 0 4px;font-size:18px}
.card-login p{text-align:center;color:var(--muted);font-size:12.5px;margin:0 0 22px}
.field{margin-bottom:12px}.field label{display:block;font-size:12px;color:var(--muted);margin-bottom:6px;font-weight:600}
.field input{width:100%;background:var(--bg2);border:1px solid var(--border);color:var(--text);padding:11px 12px;border-radius:10px;font-size:14px}
#login-err{font-size:12px;min-height:15px;margin:8px 2px 2px;color:var(--red);font-weight:600}
.btn-login{width:100%;background:var(--accent);color:#04201d;border:none;padding:12px;border-radius:10px;font-size:14.5px;font-weight:700;cursor:pointer;margin-top:6px}
.btn-login:hover{background:#2fd79a}
@media(max-width:620px){.stats{grid-template-columns:repeat(2,1fr)}.car{flex-wrap:wrap}.car .info{flex-basis:calc(100% - 56px)}.actions{flex-basis:100%;margin-left:0;margin-top:8px;width:100%}.actions .btn{flex:1}.topbar{flex-wrap:wrap;gap:8px;padding-bottom:12px}.topbar .logo h1{font-size:14px}.spacer{display:none}.userbox{flex:1 1 100%;flex-wrap:wrap;justify-content:flex-start;gap:7px}.btn-ghost{padding:7px 11px;font-size:12px}.frow{flex-wrap:wrap}.frow .fk{flex-basis:100%}}
</style></head><body>
<div id="login"><form class="card-login" id="form-login" onsubmit="doLogin(event)">
<div class="mark"><svg viewBox="0 0 24 24" fill="none" stroke="#04201d" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/></svg></div>
<h2>Upgrade Lab</h2><p>Painel de ativação de veículos</p>
<div class="field"><label>Usuário</label><input id="lu" type="text" placeholder="Digite aqui o seu usuário" autocomplete="off"></div>
<div class="field"><label>Senha</label><input id="lp" type="password" placeholder="Digite a sua senha" autocomplete="current-password"></div>
<div id="login-err"></div><button class="btn-login" type="submit">Entrar</button>
<button type="button" class="btn-ghost" style="margin-top:10px" onclick="showForgot()">Esqueci minha senha</button>
</form>
<form class="card-login" id="form-forgot" style="display:none" onsubmit="return forgotSubmit(event)">
<div class="mark"><svg viewBox="0 0 24 24" fill="none" stroke="#04201d" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/></svg></div>
<h2>Recuperar senha</h2>
<div id="fg-a"><p>Digite seu usuário. Enviaremos um código de uso único para o e-mail cadastrado.</p>
<div class="field"><label>Usuário</label><input id="fu" type="text" autocomplete="off" autocapitalize="none"></div></div>
<div id="fg-b" style="display:none"><p id="fg-hint"></p>
<div class="field"><label>Código recebido por e-mail</label><input id="fc" type="text" inputmode="numeric" autocomplete="one-time-code"></div>
<div class="field"><label>Nova senha (mín. 8)</label><input id="fp" type="password" autocomplete="new-password"></div></div>
<div id="fg-err"></div><button class="btn-login" type="submit" id="fg-btn">Enviar código</button>
<button type="button" class="btn-ghost" style="margin-top:10px" onclick="backToLogin()">Voltar ao login</button>
</form></div>
<div class="wrap">
<div class="topbar"><div class="logo"><div class="mark"><svg viewBox="0 0 24 24" fill="none" stroke="#04201d" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/></svg></div>
<div><h1>Painel de Ativação</h1><span>Upgrade Lab</span></div></div><div class="spacer"></div>
<div class="userbox"><button class="btn-ghost" id="cat-btn" style="display:none" onclick="openCat()">Loja</button><button class="btn-ghost" id="files-btn" style="display:none" onclick="openFiles()">Armazenamento</button><button class="btn-ghost" id="tec-btn" style="display:none" onclick="abrirModoTecnico()">Modo Técnico</button><button class="btn-ghost" onclick="abrirCalcChery()">Senha Chery</button><button class="btn-ghost" onclick="location.href='/chery'">Instalar Chery</button><div class="av" id="whoav"></div><div class="nm" id="whoami"></div><button class="btn-ghost" onclick="trocarSenha()">Trocar senha</button><button class="btn-ghost" onclick="logout()">Sair</button></div></div>
<div class="stats"><div class="stat"><div class="n" id="s-total">0</div><div class="l">Veículos</div></div>
<div class="stat pend"><div class="n" id="s-pend">0</div><div class="l">Pendentes</div></div>
<div class="stat act"><div class="n" id="s-act">0</div><div class="l">Ativos</div></div>
<div class="stat rev"><div class="n" id="s-rev">0</div><div class="l">Revogados</div></div>
<div class="stat old" id="s-old-box"><div class="n" id="s-old">0</div><div class="l" id="s-old-l">Desatualizados</div></div></div>
<div class="toolbar"><div class="search"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="11" cy="11" r="7"/><path d="m21 21-4.3-4.3"/></svg>
<input id="q" placeholder="Buscar por apelido, ID ou responsável..." oninput="render()"></div>
<div class="filters"><div class="chip on" data-f="all" onclick="setF(this)">Todos</div><div class="chip" data-f="mine" onclick="setF(this)">Meus</div>
<div class="chip" data-f="pending" onclick="setF(this)">Pendentes</div><div class="chip" data-f="active" onclick="setF(this)">Ativos</div>
<div class="chip" data-f="revoked" onclick="setF(this)">Revogados</div><div class="chip" data-f="old" onclick="setF(this)">Desatualizados</div><select id="ownerSel" onchange="ownerF=this.value;render()" style="background:var(--surface);border:1px solid var(--border);color:var(--text);padding:7px 10px;border-radius:999px;font-size:13px"><option value="">Responsável: todos</option></select></div></div>
<div id="pending-sec"></div><div id="owner-sum"></div><div class="sec-title" id="all-title">Todos os veículos</div><div id="list" class="list"></div></div>
<div id="modal" class="modal-ov" style="display:none"><div class="modal"><div class="mtop">
<div class="warn"><svg viewBox="0 0 24 24" fill="none" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M10.3 3.9 1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z"/><path d="M12 9v4M12 17h.01"/></svg></div>
<div><h3>Revogar acesso</h3><p class="sub" id="modal-sub">Veículo: —</p></div></div>
<div class="resp-warn" id="modal-warn-resp"></div>
<button class="opt" onclick="doRevoke(false)"><span class="opt-t">Apenas travar a loja</span><span class="opt-d">Bloqueia o catálogo neste carro. Os apps já instalados continuam funcionando.</span></button>
<button class="opt danger" onclick="doRevoke(true)"><span class="opt-t">Travar e apagar os apps</span><span class="opt-d">Bloqueia o catálogo e remove do carro os apps da sua loja já instalados.</span></button>
<button class="modal-cancel" onclick="closeModal()">Cancelar</button></div></div>
<div id="detail" class="modal-ov" style="display:none"><div class="modal"><div class="mtop" style="margin-bottom:10px">
<div style="flex:1"><h3 id="d-name">—</h3><p class="sub" id="d-id">ID —</p></div><button class="modal-x" onclick="closeDetail()">✕ Fechar</button></div>
<div id="d-head" style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-bottom:6px"></div>
<div class="ftabs" id="d-tabs" style="margin:12px 0 14px"></div>
<div id="d-actions"></div></div></div>
<div id="remote" class="modal-ov" style="display:none"><div class="modal wide"><div class="mtop" style="margin-bottom:10px">
<div style="flex:1"><h3>Acesso remoto</h3><p class="sub" id="rm-sub">Digite o código de 6 dígitos que o cliente gerou no app (Revisão › Serviços avançados › Acesso remoto).</p></div><button class="modal-x" onclick="closeRemote()">✕ Fechar</button></div>
<div id="rm-form" style="display:flex;gap:8px"><input id="rm-code" inputmode="numeric" maxlength="7" placeholder="000000" style="flex:1;font-size:20px;letter-spacing:6px;text-align:center;padding:10px;border-radius:10px;border:1px solid var(--border);background:var(--surface2);color:var(--text)"><button class="btn btn-approve" style="width:auto;padding:10px 18px" onclick="startRemote()">Iniciar</button></div>
<div id="rm-st" style="font-size:13px;color:var(--muted);margin:10px 0 8px;min-height:18px"></div>
<div id="rm-box" style="display:none"><div style="position:relative;background:#000;border-radius:10px;overflow:hidden;touch-action:none"><video id="rm-v" autoplay playsinline muted style="width:100%;max-height:70vh;display:block;object-fit:contain;cursor:pointer;touch-action:none"></video><button onclick="rmFs()" title="Tela cheia" style="position:absolute;top:8px;right:8px;width:38px;height:38px;border:none;border-radius:9px;background:#0009;color:#fff;font-size:17px;cursor:pointer;z-index:3">⛶</button></div>
<div style="display:grid;grid-template-columns:repeat(4,1fr);gap:6px;margin-top:8px"><button class="btn" style="background:var(--surface2);color:var(--text);border:1px solid var(--border)" onclick="rmKey('back')">◀ Voltar</button><button class="btn" style="background:var(--surface2);color:var(--text);border:1px solid var(--border)" onclick="rmKey('home')">● Início</button><button class="btn" style="background:var(--surface2);color:var(--text);border:1px solid var(--border)" onclick="rmKey('recents')">▢ Recentes</button><button class="btn btn-revoke" onclick="stopRemote('Sessão encerrada.')">Encerrar</button></div>
<div style="display:flex;gap:6px;margin-top:8px"><input id="rm-txt" placeholder="Texto para digitar no campo selecionado" style="flex:1;padding:9px;border-radius:10px;border:1px solid var(--border);background:var(--surface2);color:var(--text)"><button class="btn" style="width:auto;padding:9px 14px;background:var(--surface2);color:var(--text);border:1px solid var(--border)" onclick="rmText()">Digitar</button></div>
<div style="font-size:11.5px;color:var(--faint);margin-top:6px">Toque = toque · segurar = toque longo · arrastar = deslizar · rodinha do mouse = rolar.</div></div>
</div></div>
<div id="files" class="modal-ov" style="display:none"><div class="modal wide"><div class="mtop" style="margin-bottom:12px">
<div style="flex:1"><h3>Armazenamento (R2)</h3><p class="sub">O que está guardado no Cloudflare. Para adicionar apps e arquivos, use a aba Loja.</p></div><button class="modal-x" onclick="closeFiles()">✕ Fechar</button></div>
<div class="ftabs" id="f-tabs"></div>
<div class="fnote" id="f-note" style="display:none"></div>
<div id="st-sum"></div><div class="upbox" id="up-box" style="display:none"><div style="font-size:12.5px;font-weight:700;margin-bottom:8px" id="up-title">Enviar para Apps</div><div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">
<input type="text" id="up-sub" placeholder="pasta do jogo (ex.: re4)" style="flex:1;min-width:140px;display:none">
<input type="file" id="up-file" multiple style="font-size:12.5px;color:var(--muted)">
<button class="btn btn-reapprove" id="up-go" onclick="startUpload()">Enviar</button></div>
<div id="up-msg" style="font-size:12.5px;color:var(--muted);margin-top:8px">Arquivos com o mesmo nome são substituídos. Pode fechar outras abas, mas não esta, até terminar.</div>
<div class="bar" id="up-bar"><div></div></div></div>
<input type="text" id="f-q" placeholder="Filtrar arquivos..." oninput="renderFiles()" style="width:100%;background:var(--bg2);border:1px solid var(--border);color:var(--text);padding:9px 11px;border-radius:9px;font-size:13px;margin-bottom:6px">
<div id="f-list"><div class="empty">Carregando…</div></div></div></div>
<div id="cat" class="modal-ov" style="display:none"><div class="modal wide"><div class="mtop" style="margin-bottom:12px">
<div style="flex:1"><h3 id="cat-title">Loja (catálogo)</h3><p class="sub" id="cat-sub">Apps que aparecem na loja dos carros. Salvou, já vale pros carros.</p></div><button class="modal-x" onclick="closeCat()">✕ Fechar</button></div>
<div id="cat-body"><div class="empty">Carregando…</div></div>
<div id="cat-msg" style="font-size:12.5px;color:var(--muted);margin-top:10px"></div><div class="bar" id="cat-bar"><div></div></div></div></div>
<div id="toast"></div>
<script>
var TOKEN=null,currentUser=null,cars=[],filter="all",ownerF="",revokeTarget=null,latest=0,testLatest=0,canFiles=false,files=[],uploading=false;
try{TOKEN=localStorage.getItem('ubyd_token');currentUser=localStorage.getItem('ubyd_user');}catch(e){}
function grabToken(r){var t=r.headers.get('X-Token');if(t){TOKEN=t;try{localStorage.setItem('ubyd_token',t);}catch(e){}}}
function api(path,opts){opts=opts||{};opts.headers=opts.headers||{};if(TOKEN)opts.headers['Authorization']='Bearer '+TOKEN;
 if(opts.body){opts.headers['Content-Type']='application/json';opts.body=JSON.stringify(opts.body);}
 return fetch(path,opts).then(function(r){if(r.status===401){doLogout();throw new Error('unauth');}grabToken(r);return r.json();});}
function userColor(n){n=(n||'').toLowerCase();if(n==='euler')return '#2bb0a6';if(n==='luis')return '#4f8cff';if(n==='richard')return '#b084f5';return '#8793a6';}
function respChip(n){if(!n)return '';var c=userColor(n);return '<span class="resp" style="color:'+c+';background:'+c+'22"><span class="dot" style="background:'+c+'"></span>'+n+'</span>';}
function carSvg(){return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M5 13l1.5-4.5A2 2 0 0 1 8.4 7h7.2a2 2 0 0 1 1.9 1.5L19 13"/><path d="M4 17h16v-2a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v2z"/><circle cx="7.5" cy="17.5" r="1.5"/><circle cx="16.5" cy="17.5" r="1.5"/></svg>';}
function badge(s){if(s==="pending")return '<span class="badge pending">Pendente</span>';if(s==="active")return '<span class="badge active">Ativo</span>';return '<span class="badge revoked">Revogado</span>';}
function actionsFor(c){if(c.status==="pending")return '<button class="btn btn-approve" onclick="event.stopPropagation();openDetail(\\''+c.id+'\\')">Aprovar</button>';
 if(c.status==="active")return '<button class="btn btn-revoke" onclick="event.stopPropagation();openRevoke(\\''+c.id+'\\')">Revogar</button>';
 return '<button class="btn btn-reapprove" onclick="event.stopPropagation();openDetail(\\''+c.id+'\\')">Reativar</button>';}
function planBadge(p){var m={basico:['Básico','#8793a6'],intermediario:['Intermediário','#4f8cff'],premium:['Premium','#f5a623']};var x=m[p]||m.basico;return '<span class="pbadge" style="color:'+x[1]+';background:'+x[1]+'22">'+x[0]+'</span>';}
function planName(p){return p==='premium'?'Premium':p==='intermediario'?'Intermediário':'Básico';}
function grupoName(g){return g==='byd_google'?'BYD · Google':g==='chery'?'Chery':g==='geely'?'Geely':'BYD · Simples';}
function grupoBadge(g){var m={byd_simples:['BYD Simples','#8793a6'],byd_google:['BYD Google','#34c759'],chery:['Chery','#ff8f4f'],geely:['Geely','#b57bff']};var x=m[g]||m.byd_simples;return '<span class="pbadge" style="color:'+x[1]+';background:'+x[1]+'22">'+x[0]+'</span>';}
/* versão do app / Android */
function isOld(c){return !!c._x&&latest>0&&(c.vc||0)<latest;}
function verBadge(c){if(!c._x)return '<span class="pbadge" title="Carregando versão..." style="color:#8793a6;background:#8793a622">…</span>';var col=!c.vc?'#f5a623':(isOld(c)?'#f5a623':'#27c08a');var t=c.vc?('v'+c.vc):'v12 ou anterior';
 return '<span class="pbadge" title="Versão do app Upgrade Lab" style="color:'+col+';background:'+col+'22">'+t+'</span>';}
function androidName(s){var m={24:'7',25:'7.1',26:'8',27:'8.1',28:'9',29:'10',30:'11',31:'12',32:'12L',33:'13',34:'14',35:'15',36:'16'};return s?('Android '+(m[s]||('API '+s))):'';}
function androidBadge(c){if(!c.sdk)return '';return '<span class="pbadge" style="color:#8fb3ff;background:#8fb3ff22">'+androidName(c.sdk)+'</span>';}
function carHtml(c){var resp=c.owner?'<span class="sep">·</span> Responsável: '+respChip(c.owner):'<span class="sep">·</span> <span style="color:var(--faint)">sem responsável</span>';
 var extra=(c.status==="revoked"&&c.wipe)?' <span class="sep">·</span> <span class="wiped">apps apagados</span>':'';
 var pb=(c.status==="active")?' '+planBadge(c.plan)+' '+grupoBadge(c.grupo):'';
 return '<div class="car '+(c.status==="pending"?"pending":"")+'" onclick="openDetail(\\''+c.id+'\\')"><div class="ico">'+carSvg()+'</div>'
  +'<div class="info"><div class="name">'+c.nome+' '+badge(c.status)+pb+' '+verBadge(c)+' '+androidBadge(c)+'</div><div class="meta">ID <code>'+c.id+'</code> '+resp+' <span class="sep">·</span> visto '+c.seen+extra+'</div></div>'
  +'<div class="actions">'+actionsFor(c)+'</div></div>';}
/* v245: ao buscar um responsável, mostra quantos carros ele tem (ativos/pendentes/revogados) */
function fillOwnerSel(){var sel=document.getElementById('ownerSel');if(!sel)return;var m={},sem=0;cars.forEach(function(c){if(c.owner)m[c.owner.toLowerCase()]=c.owner;else sem++;});
 var ks=Object.keys(m).sort(),sig=ks.join(',')+'|'+sem;if(sel.dataset.sig===sig)return;sel.dataset.sig=sig;
 sel.innerHTML='<option value="">Responsável: todos</option>'+ks.map(function(k){return '<option value="'+k+'">'+m[k]+'</option>';}).join('')+(sem?'<option value="-">Sem responsável</option>':'');sel.value=ownerF;}
function pickOwner(n){ownerF=n;document.getElementById('q').value='';var sel=document.getElementById('ownerSel');if(sel)sel.value=n;render();}
/* v245: quantos carros cada responsável tem (pelo campo Responsável, não pelo nome do carro) */
function ownerSummary(q){var el=document.getElementById('owner-sum');if(!el)return;
 var m={};cars.forEach(function(c){if(!c.owner)return;var k=c.owner.toLowerCase();
  if(ownerF){if(k!==ownerF)return;}else if(!q||k.indexOf(q)<0)return;
  m[k]=m[k]||{n:c.owner,t:0,a:0,p:0,r:0};m[k].t++;if(c.status==='active')m[k].a++;else if(c.status==='pending')m[k].p++;else m[k].r++;});
 var ks=Object.keys(m);if(!ks.length){el.innerHTML='';return;}
 el.innerHTML='<div class="list" style="margin-bottom:14px">'+ks.map(function(k){var x=m[k],col=userColor(x.n),on=ownerF===k;
  return '<div class="car" style="border-color:'+col+'55"'+(on?'':' data-n="'+k+'" onclick="pickOwner(this.dataset.n)"')+'><div class="info"><div class="name">Responsável: '+respChip(x.n)+' <b style="font-size:20px;margin-left:6px">'+x.t+'</b> '+(x.t===1?'veículo':'veículos')+'</div>'
   +'<div class="meta">'+x.a+' ativo'+(x.a===1?'':'s')+' <span class="sep">·</span> '+x.p+' pendente'+(x.p===1?'':'s')+' <span class="sep">·</span> '+x.r+' revogado'+(x.r===1?'':'s')+'</div></div>'
   +'<div class="actions">'+(on?'<button class="btn btn-ghost" onclick="pickOwner(&quot;&quot;)">Limpar</button>':'<button class="btn btn-ghost">Ver só os carros dele</button>')+'</div></div>';}).join('')+'</div>';}
function setF(el){var cs=document.querySelectorAll('.chip');for(var i=0;i<cs.length;i++)cs[i].classList.remove('on');el.classList.add('on');filter=el.dataset.f;render();}
function isMine(c){return c.owner&&currentUser&&c.owner.toLowerCase()===currentUser.toLowerCase();}
function render(){var q=(document.getElementById('q').value||"").toLowerCase();
 var pend=cars.filter(function(c){return c.status==="pending"&&(!ownerF||(ownerF==='-'?!c.owner:(c.owner||'').toLowerCase()===ownerF));});
 var ps=document.getElementById('pending-sec');
 if(pend.length&&(filter==="all"||filter==="pending")){ps.innerHTML='<div class="sec-title" style="color:var(--amber)">Aguardando aprovação ('+pend.length+')</div><div class="list">'+pend.map(carHtml).join('')+'</div>';}else ps.innerHTML='';
 var rows=cars.filter(function(c){if(ownerF){if(ownerF==='-'){if(c.owner)return false;}else if((c.owner||'').toLowerCase()!==ownerF)return false;}if(filter==="mine"){if(!isMine(c))return false;}else if(filter==="old"){if(!isOld(c))return false;}else if(filter!=="all"&&c.status!==filter)return false;
  if(q){var hay=(c.nome+' '+c.id+' '+(c.owner||'')).toLowerCase();if(hay.indexOf(q)<0)return false;}
  if((filter==="all"||filter==="pending")&&c.status==="pending")return false;return true;});
 var l=document.getElementById('list'),gen=++rGen;
 if(!rows.length){l.innerHTML='<div class="empty">Nenhum veículo nesta visão.</div>';}
 else{l.innerHTML=rows.slice(0,50).map(carHtml).join('');var k=50;
  (function mais(){if(gen!==rGen||k>=rows.length)return;setTimeout(function(){if(gen!==rGen)return;l.insertAdjacentHTML('beforeend',rows.slice(k,k+50).map(carHtml).join(''));k+=50;mais();},30);})();}
 fillOwnerSel();document.getElementById('all-title').textContent=(q||ownerF||filter!=="all")?('Veículos nesta visão ('+rows.length+')'):('Todos os veículos ('+rows.length+')');
 ownerSummary(q);
 document.getElementById('s-total').textContent=cars.length;
 document.getElementById('s-pend').textContent=cars.filter(function(c){return c.status==="pending";}).length;
 document.getElementById('s-act').textContent=cars.filter(function(c){return c.status==="active";}).length;
 document.getElementById('s-rev').textContent=cars.filter(function(c){return c.status==="revoked";}).length;
 var old=cars.filter(isOld).length;document.getElementById('s-old').textContent=latest?old:'—';
 document.getElementById('s-old-l').textContent=latest?('Abaixo da v'+latest):'Desatualizados';
 document.getElementById('s-old-box').className='stat old'+(latest&&!old?' ok':'');}
var CARS_CACHE='ubyd_cars_v1',xGen=0,rGen=0;
function cacheCars(){try{localStorage.setItem(CARS_CACHE,JSON.stringify({latest:latest,testLatest:testLatest,cars:cars}));}catch(e){}}
function paintFromCache(){if(cars.length)return;try{var c=JSON.parse(localStorage.getItem(CARS_CACHE)||'null');if(c&&c.cars&&c.cars.length){cars=c.cars;cars.forEach(function(x){x._stale=true;});latest=c.latest||0;testLatest=c.testLatest||0;render();}}catch(e){}}
/* pendentes primeiro, depois os vistos mais recentemente */
function sortCars(a){return a.sort(function(x,y){var px=x.status==='pending'?1:0,py=y.status==='pending'?1:0;if(px!==py)return py-px;return (y.seenTs||y.regTs||0)-(x.seenTs||x.regTs||0);});}
var XKEYS=['vc','sdk','au','deviceOwner','doWhen','doDetail','doInfo','cmdPending','test'];
function mergeExtra(c,e){XKEYS.forEach(function(k){if(k in e)c[k]=e[k];});if(e.seenTs&&e.seenTs>=(c.seenTs||0)){c.seenTs=e.seenTs;c.seen=e.seen;}c._x=true;c._stale=false;}
/* v245: fase 1 = só o cadastro (rápido, já dá para aprovar); fase 2 = extras em lotes de 50, preenchendo aos poucos */
function loadCars(){paintFromCache();var gen=++xGen;
 api('/api/cars?lite=1').then(function(res){if(gen!==xGen)return;var old={};cars.forEach(function(c){old[c.id]=c;});
  cars=sortCars((res.cars||[]).map(function(c){var o=old[c.id];if(o&&o._x){mergeExtra(c,o);c._stale=true;}return c;}));
  latest=res.latest||0;testLatest=res.testLatest||0;canFiles=!!res.files;document.getElementById('files-btn').style.display=canFiles?'':'none';document.getElementById('cat-btn').style.display=canFiles?'':'none';document.getElementById('tec-btn').style.display='';if(res.me){currentUser=res.me;setWho();}render();loadExtras(gen);}).catch(function(){});}
function loadExtras(gen){var ids=cars.map(function(c){return c.id;}),i=0;
 function next(){if(gen!==xGen)return;if(i>=ids.length){cacheCars();return;}var lote=ids.slice(i,i+50);i+=50;
  api('/api/cars-extra',{method:'POST',body:{ids:lote}}).then(function(r){if(gen!==xGen)return;var ex=(r&&r.extra)||{};
   cars.forEach(function(c){if(ex[c.id])mergeExtra(c,ex[c.id]);});render();next();}).catch(function(){next();});}
 next();}
function abrirModoTecnico(){var started=Date.now();var t=setTimeout(function(){if(Date.now()-started<2000){alert('Abra no celular do técnico, com o app Upgrade Lab instalado. Se não abrir, instale o app e tente de novo.');}},700);window.addEventListener('blur',function(){clearTimeout(t);},{once:true});location.href='upgradelab://tec';}

/* Calculadora da senha do menu de engenharia (Chery/Jaecoo/Omoda, DesaySV). Cálculo 100% no navegador.
   v1: (802018 x productID[7]) mod 1e6 · v2: (566789 x productID[6] x ranNum[4]) mod 1e6
   v3/v3.1: últimos 6 hex do AES-CMAC(chave fixa, VIN+RAND+salt) · salt v3="0123", v3.1="6789". */
function ccKey(){return new Uint8Array([49,105,112,96,250,166,180,213,165,173,28,77,154,59,208,122]);}
function ccZ(){return new Uint8Array(16);}
function ccXor(a,b){var t=new Uint8Array(16);for(var i=0;i<16;i++)t[i]=(a[i]||0)^(b[i]||0);return t;}
function ccDbl(e){var r=new Uint8Array(16),t=0;for(var n=15;n>=0;n--){var i=e[n]||0;r[n]=(i<<1&255)|t;t=(128&i)?1:0;}if((e[0]||0)&128)r[15]^=0x87;return r;}
async function ccAes(key,data){var k=await crypto.subtle.importKey('raw',key,{name:'AES-CBC'},false,['encrypt']);return new Uint8Array(await crypto.subtle.encrypt({name:'AES-CBC',iv:ccZ()},k,data)).slice(0,16);}
async function ccCmac(key,msg){var L=await ccAes(key,ccZ());var K1=ccDbl(L),K2=ccDbl(K1);var n=Math.max(1,Math.ceil(msg.length/16));var comp=msg.length>0&&msg.length%16===0;var X=ccZ();for(var i=0;i<n-1;i++){X=await ccAes(key,ccXor(X,msg.slice(16*i,16*(i+1))));}var last=msg.slice((n-1)*16);var M;if(comp){M=ccXor(last,K1);}else{var p=new Uint8Array(16);p.set(last);p[last.length]=0x80;M=ccXor(p,K2);}return ccAes(key,ccXor(X,M));}
async function ccV3(vin,rand,salt){var msg=new TextEncoder().encode(vin+rand+salt);var tag=await ccCmac(ccKey(),msg);var hex='';for(var i=0;i<tag.length;i++){var hh=tag[i].toString(16);if(hh.length<2)hh='0'+hh;hex+=hh;}return hex.slice(-6);}
function ccPad6(s){while(s.length<6)s='0'+s;return s.slice(-6);}
function ccV1(pid){return ccPad6(String(802018*Number(pid)));}
function ccV2(pid,ran){return ccPad6((566789n*BigInt(pid)*BigInt(ran)).toString());}
function ccClose(){var m=document.getElementById('cc-modal');if(m)m.remove();}
function ccFields(){var v=document.getElementById('cc-ver').value;var f=document.getElementById('cc-fields');var ip='width:100%;height:42px;border-radius:9px;background:var(--surface);color:var(--text);border:1px solid var(--border2);padding:0 11px;font-family:monospace;font-size:15px;box-sizing:border-box';var h='';
 if(v==='v1'){h='<div class="sec-title" style="margin:0 0 4px">Últimos 7 dígitos do productID</div><input id="cc-a" inputmode="numeric" maxlength="7" placeholder="1234567" style="'+ip+'">';}
 else if(v==='v2'){h='<div class="sec-title" style="margin:0 0 4px">Últimos 6 dígitos do productID</div><input id="cc-a" inputmode="numeric" maxlength="6" placeholder="123456" style="'+ip+'"><div class="sec-title" style="margin:12px 0 4px">ranNum (4 dígitos, na tela)</div><input id="cc-b" inputmode="numeric" maxlength="4" placeholder="5941" style="'+ip+'">';}
 else{h='<div class="sec-title" style="margin:0 0 4px">VIN completo (17)</div><input id="cc-a" maxlength="17" placeholder="LNNBBDEE9SC037568" style="'+ip+'"><div class="sec-title" style="margin:12px 0 4px">RAND (4 dígitos, na tela)</div><input id="cc-b" inputmode="numeric" maxlength="4" placeholder="5941" style="'+ip+'">';}
 f.innerHTML=h;document.getElementById('cc-out').textContent='••••••';}
async function ccCalc(){var v=document.getElementById('cc-ver').value;var out=document.getElementById('cc-out');try{var a=(document.getElementById('cc-a').value||'').trim();
 if(v==='v1'){a=a.replace(/\\D/g,'').slice(0,7);if(a.length!==7){out.textContent='productID: 7 dígitos';return;}out.textContent=ccV1(a);return;}
 var b=(document.getElementById('cc-b').value||'').trim().replace(/\\D/g,'').slice(0,4);
 if(v==='v2'){a=a.replace(/\\D/g,'').slice(0,6);if(a.length!==6||b.length!==4){out.textContent='6 díg + 4 díg';return;}out.textContent=ccV2(a,b);return;}
 a=a.replace(/[^a-z0-9]/gi,'').toUpperCase().slice(0,17);if(a.length!==17||b.length!==4){out.textContent='VIN 17 + RAND 4';return;}
 out.textContent=await ccV3(a,b,v==='v31'?'6789':'0123');}catch(e){out.textContent='erro';}}
function abrirCalcChery(){var ov=document.createElement('div');ov.className='modal-ov';ov.id='cc-modal';ov.onclick=function(e){if(e.target===ov)ccClose();};
 ov.innerHTML='<div class="modal"><div class="mtop"><div style="flex:1"><h3>Senha de engenharia — Chery</h3><p class="sub">Libera o ADB no menu de engenharia (DesaySV). Ajustes → Sistema → toque "Informações da versão" 10x → "Encryption". Escolha a versão que a janela mostra.</p></div><button class="modal-x" onclick="ccClose()">✕</button></div>'
  +'<div class="sec-title" style="margin:4px 0 4px">Versão da janela</div>'
  +'<select id="cc-ver" style="width:100%;height:42px;border-radius:9px;background:var(--surface);color:var(--text);border:1px solid var(--border2);padding:0 10px;font-size:14px;box-sizing:border-box"><option value="v1">Versão 1.0</option><option value="v2">Versão 2.0</option><option value="v3" selected>Versão 3.0</option><option value="v31">Versão 3.1</option></select>'
  +'<div id="cc-fields" style="margin-top:12px"></div>'
  +'<button class="btn" style="width:100%;margin-top:14px" onclick="ccCalc()">Calcular senha</button>'
  +'<div style="margin-top:14px;text-align:center"><div class="sec-title" style="margin:0 0 2px">Senha para digitar no carro</div><div id="cc-out" style="font-family:monospace;font-size:28px;font-weight:700;letter-spacing:6px">••••••</div></div>'
  +'<button class="modal-cancel" onclick="ccClose()">Fechar</button></div>';
 document.body.appendChild(ov);ov.style.display='flex';document.getElementById('cc-ver').addEventListener('change',ccFields);ccFields();}
function rejectCar(id){if(!confirm('Recusar o acesso deste veículo? Ele sai da lista e a central mostra que o acesso foi recusado pela Upgrade Lab.'))return;
 api('/api/reject',{method:'POST',body:{id:id}}).then(function(){toast('Acesso recusado');closeDetail();loadCars();}).catch(function(){toast('Não consegui recusar agora');});}
function approve(id){api('/api/approve',{method:'POST',body:{id:id}}).then(function(){toast("✓ Ativado");loadCars();}).catch(function(){});}
function openRevoke(id){revokeTarget=id;var c=cars.filter(function(x){return x.id===id;})[0];
 document.getElementById('modal-sub').textContent='Veículo: '+c.nome+'  ('+c.id+')';
 var w=document.getElementById('modal-warn-resp');
 if(c.owner&&currentUser&&c.owner.toLowerCase()!==currentUser.toLowerCase()){w.style.display='block';w.innerHTML='⚠ Este veículo é responsabilidade de <b>'+c.owner+'</b>. Você (<b>'+currentUser+'</b>) está prestes a mexer no carro de outro responsável.';}else{w.style.display='none';}
 document.getElementById('modal').style.display='flex';}
var RM=null;
function openRemote(){rmBind();document.getElementById('remote').style.display='flex';var c=document.getElementById('rm-code');c.value='';rmSt('');setTimeout(function(){c.focus();},50);}
function closeRemote(){stopRemote('');document.getElementById('remote').style.display='none';}
function rmSt(t){document.getElementById('rm-st').textContent=t;}
function startRemote(){var code=document.getElementById('rm-code').value.replace(/\\D/g,'');if(code.length!==6){rmSt('O código tem 6 dígitos.');return;}
 stopRemote('');rmSt('Validando o código…');
 api('/api/remote/start',{method:'POST',body:{code:code}}).then(function(r){
  RM={sid:r.sid,car:r.car,ice:[],done:false};document.getElementById('rm-sub').textContent='Carro: '+r.name+' ('+r.car+')';
  document.getElementById('rm-form').style.display='none';document.getElementById('rm-box').style.display='block';rmSt('Conectando ao carro…');
  var ws=new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/api/remote/ws?sid='+encodeURIComponent(r.sid)+'&t='+encodeURIComponent(TOKEN));RM.ws=ws;var me=RM;
  ws.onmessage=function(e){if(me.done)return;var m;try{m=JSON.parse(e.data);}catch(x){return;}
   if(m.t==='hello'){me.ice=m.ice||[];if(m.online){rmSt('Pedindo permissão ao motorista… (aparece na tela da central)');ws.send(JSON.stringify({t:'rreq'}));}else rmSt('O carro está offline. Esperando ele conectar…');}
   else if(m.t==='online'){rmSt('Pedindo permissão ao motorista…');ws.send(JSON.stringify({t:'rreq'}));}
   else if(m.t==='offline'){rmSt('O carro desconectou.');}
   else if(m.t==='rres'){if(m.ok)rmSt('Permitido. Abrindo a tela…');else stopRemote(m.msg||'O motorista negou o acesso remoto.');}
   else if(m.t==='rend'){stopRemote(m.msg||'O motorista encerrou o acesso remoto.');}
   else if(m.t==='offer'){rmOffer(me,m.sdp);}
   else if(m.t==='error'){rmSt('O carro avisou: '+(m.msg||'erro'));}};
  ws.onclose=function(){if(!me.done)stopRemote('Conexão encerrada.');};
 }).catch(function(e){rmSt((e&&e.message)||'Código inválido ou expirado.');});}
function rmOffer(me,sdp){try{if(me.pc)me.pc.close();}catch(e){}var pc=new RTCPeerConnection({iceServers:me.ice});me.pc=pc;var v=document.getElementById('rm-v');
 pc.ontrack=function(e){var ms=new MediaStream([e.track]);v.srcObject=ms;
  try{e.receiver.jitterBufferTarget=0;}catch(_){}try{e.receiver.playoutDelayHint=0;}catch(_){}
  var p=v.play();if(p&&p.catch)p.catch(function(){});};
 pc.onconnectionstatechange=function(){var s=pc.connectionState;if(s==='connected'){rmSt('Conectado · você está controlando a central');rmFs();}else if(s==='failed')rmSt('Não consegui receber a tela nesta rede.');};
 pc.setRemoteDescription({type:'offer',sdp:sdp}).then(function(){return pc.createAnswer();}).then(function(a){return pc.setLocalDescription(a);})
  .then(function(){return new Promise(function(res){if(pc.iceGatheringState==='complete')return res();var t=setTimeout(res,2500);pc.addEventListener('icegatheringstatechange',function(){if(pc.iceGatheringState==='complete'){clearTimeout(t);res();}});});})
  .then(function(){if(me.done)return;me.ws.send(JSON.stringify({t:'ranswer',sdp:pc.localDescription.sdp}));rmSt('Conectando o vídeo…');});}
function rmFs(){var el=document.getElementById('rm-box');if(!el||document.fullscreenElement)return;
 try{if(el.requestFullscreen){var pr=el.requestFullscreen();if(pr&&pr.then)pr.then(function(){try{screen.orientation.lock('landscape').catch(function(){});}catch(e){}}).catch(function(){});}
  else if(el.webkitRequestFullscreen){el.webkitRequestFullscreen();}}catch(e){}}
function rmExitFs(){try{if(document.fullscreenElement)document.exitFullscreen();else if(document.webkitFullscreenElement&&document.webkitExitFullscreen)document.webkitExitFullscreen();}catch(e){}}
function stopRemote(msg){rmExitFs();if(RM){RM.done=true;try{RM.ws.send(JSON.stringify({t:'rstop'}));}catch(e){}try{RM.ws.close();}catch(e){}try{if(RM.pc)RM.pc.close();}catch(e){}RM=null;}
 var v=document.getElementById('rm-v');if(v)v.srcObject=null;document.getElementById('rm-box').style.display='none';document.getElementById('rm-form').style.display='flex';if(msg)rmSt(msg);}
function rmSend(o){if(RM&&RM.ws&&RM.ws.readyState===1){o.t='rin';RM.ws.send(JSON.stringify(o));}}
function rmKey(k){rmSend({k:k});}
function rmText(){var e=document.getElementById('rm-txt');if(!e.value)return;rmSend({k:'text',txt:e.value});e.value='';}
function rmPos(ev){var v=document.getElementById('rm-v');var r=v.getBoundingClientRect();var vw=v.videoWidth||16,vh=v.videoHeight||9;
 var s=Math.min(r.width/vw,r.height/vh),w=vw*s,h=vh*s,ox=r.left+(r.width-w)/2,oy=r.top+(r.height-h)/2;
 return {x:Math.max(0,Math.min(1,(ev.clientX-ox)/w)),y:Math.max(0,Math.min(1,(ev.clientY-oy)/h)),px:ev.clientX,py:ev.clientY};}
function rmBind(){var v=document.getElementById('rm-v'),d=null;if(!v||v._rm)return;v._rm=1;
 v.addEventListener('pointerdown',function(ev){ev.preventDefault();try{v.setPointerCapture(ev.pointerId);}catch(e){}d=rmPos(ev);d.t=Date.now();});
 v.addEventListener('pointerup',function(ev){if(!d)return;var u=rmPos(ev),dt=Date.now()-d.t,mv=Math.hypot(u.px-d.px,u.py-d.py);
  if(mv<10)rmSend({k:dt>550?'long':'tap',x:d.x,y:d.y});else rmSend({k:'swipe',x:d.x,y:d.y,x2:u.x,y2:u.y,ms:Math.max(120,Math.min(1500,dt))});d=null;});
 v.addEventListener('wheel',function(ev){ev.preventDefault();var p=rmPos(ev),dy=ev.deltaY>0?-0.25:0.25;rmSend({k:'swipe',x:p.x,y:p.y,x2:p.x,y2:Math.max(0,Math.min(1,p.y+dy)),ms:250});},{passive:false});}
function closeModal(){document.getElementById('modal').style.display='none';revokeTarget=null;}
function doRevoke(wipe){api('/api/revoke',{method:'POST',body:{id:revokeTarget,wipe:wipe}}).then(function(){toast(wipe?"✕ Revogado — apps serão removidos":"✕ Revogado");closeModal();loadCars();}).catch(function(){});}
function openDetail(id){var c=cars.filter(function(x){return x.id===id;})[0];if(!c)return;
 if(!c._x||c._stale){var cc=c;api('/api/cars-extra',{method:'POST',body:{ids:[id]}}).then(function(r){var e=r&&r.extra&&r.extra[id];if(e){mergeExtra(cc,e);render();}if(!cc._x)cc._x=true;openDetail(id);}).catch(function(){cc._x=true;openDetail(id);});return;}
 document.getElementById('d-name').textContent=c.nome;
 document.getElementById('d-id').textContent='ID '+c.id+'  ·  registrado '+c.reg+'  ·  visto '+c.seen;
 document.getElementById('d-head').innerHTML=badge(c.status)+(c.status==="active"?' '+planBadge(c.plan)+' '+grupoBadge(c.grupo):'')+' '+verBadge(c)+' '+androidBadge(c)+' '+(c.owner?('Responsável: '+respChip(c.owner)):'<span style="color:var(--faint);font-size:12px">sem responsável</span>');
 chosenPlan=c.plan||'basico'; chosenGrupo=c.grupo||'byd_simples';
 var T={};var h=planPicker(chosenPlan);
 if(c.ask) h+=groupPicker(chosenGrupo);
 else h+='<div class="sec-title" style="margin:2px 0 12px">Pacote: <span style="color:var(--text)">'+grupoName(c.grupo||'byd_simples')+'</span> <span style="color:var(--faint);font-weight:400">· definido pelo modelo</span></div>';
 h+='<div id="plan-prev" style="margin:-4px 0 14px"></div>';
 if(c.status==='pending'){ h+='<button class="btn btn-approve" style="width:100%" onclick="activate(\\''+c.id+'\\')">Ativar com este plano</button>';
   h+='<button class="btn" style="width:100%;margin-top:8px;background:transparent;border:1px solid var(--red);color:var(--red)" onclick="rejectCar(\\''+c.id+'\\')">Recusar acesso</button>'; }
 else if(c.status==='active'){ h+='<button class="btn btn-reapprove" style="width:100%;margin-bottom:8px" onclick="activate(\\''+c.id+'\\')">Salvar plano</button>';
   h+='<button class="btn btn-revoke" style="width:100%" onclick="openRevoke(\\''+c.id+'\\')">Revogar acesso</button>'; }
 else h+='<button class="btn btn-reapprove" style="width:100%" onclick="activate(\\''+c.id+'\\')">Reativar com este plano</button>';
 T.plano=h;h='';
 h+='<div class="sec-title" style="margin:16px 0 6px">Device Owner <span style="color:var(--faint);font-weight:400">· via ADB</span></div>';
 h+='<div style="font-size:12.5px;margin-bottom:8px">'+(c.deviceOwner===true?('<span style="color:#27c08a;font-weight:650">● Ativo</span>'+(c.doWhen?' <span style="color:var(--faint)">· '+c.doWhen+'</span>':'')):(c.deviceOwner===false?'<span style="color:#f2c25b">○ Sem Device Owner</span>':'<span style="color:var(--faint)">estado ainda não reportado pelo carro</span>'))+(c.doDetail?'<div style="color:var(--faint);font-size:11.5px;margin-top:3px">'+esc(c.doDetail)+'</div>':'')+'</div>';
 if(c.deviceOwner!==true&&c.doInfo) h+='<div style="font-size:11.5px;background:var(--surface2);border:1px solid var(--border);border-radius:10px;padding:9px 11px;margin-bottom:10px;white-space:pre-wrap;line-height:1.45;max-height:260px;overflow:auto"><b style="color:#f2c25b">Por que não setou (última tentativa)</b>\\n'+esc(c.doInfo)+'</div>';
 if(c.cmdPending==='set-do') h+='<div style="color:#f2c25b;font-size:12.5px;background:var(--amber-bg);border:1px solid #5a470f;border-radius:10px;padding:10px 12px">Comando enviado — aguardando o carro aplicar. Abra o Upgrade Lab no carro; se pedir, toque em "Sempre permitir".</div>';
 else if(c.deviceOwner!==true) h+='<button class="btn btn-approve" style="width:100%" onclick="setDo(\\''+c.id+'\\')">Setar Device Owner</button>';
 if(c.cmdPending==='remove-do') h+='<div style="color:#f2c25b;font-size:12.5px;background:var(--amber-bg);border:1px solid #5a470f;border-radius:10px;padding:10px 12px;margin-top:10px">Removendo Device Owner — aguardando o carro aplicar (até ~30s).</div>';
 else if(c.deviceOwner===true) h+='<button class="btn" style="width:100%;margin-top:10px;background:var(--surface2);color:#f2c25b;border:1px solid #5a470f" onclick="removeDo(\\''+c.id+'\\')">Remover Device Owner</button>';
 h+='<div class="sec-title" style="margin:20px 0 6px">Início automático <span style="color:var(--faint);font-weight:400">· via acessibilidade</span></div>';
 h+='<div style="font-size:12.5px;margin-bottom:8px;color:var(--faint)">Religa o início automático do app (abre a tela da BYD e liga o botão sozinho). Só funciona em carro já na versão nova.</div>';
 if(c.cmdPending==='enable-autostart') h+='<div style="color:#f2c25b;font-size:12.5px;background:var(--amber-bg);border:1px solid #5a470f;border-radius:10px;padding:10px 12px">Comando enviado — aguardando o carro religar o início automático.</div>';
 else h+='<button class="btn" style="width:100%;background:var(--surface2);color:var(--text);border:1px solid var(--border)" onclick="enableAutostart(\\''+c.id+'\\')">Reativar início automático</button>';
 h+='<div class="sec-title" style="margin:20px 0 6px">Acesso remoto <span style="color:var(--faint);font-weight:400">· tela da central, com o código do cliente</span></div>';
 h+='<button class="btn btn-approve" style="width:100%" onclick="openRemote()">Abrir acesso remoto</button>';
 T.dono=h;h='';
 h+='<div class="sec-title" style="margin:0 0 6px">Canal de teste</div>';
 h+='<div style="font-size:12.5px;margin-bottom:8px">'+(c.test?('<span style="color:#f5a623;font-weight:650">● Recebe a versão de teste</span>'+(testLatest?(' <span style="color:var(--faint)">(v'+testLatest+(c.vc?(c.vc>=testLatest?' — já atualizado':' — carro na v'+c.vc):'')+')</span>'):'')):'<span style="color:var(--faint)">usa a versão normal</span>')+'</div>';
 if(c.test) h+='<button class="btn" style="width:100%;background:var(--surface2);color:var(--muted);border:1px solid var(--border)" onclick="setTest(\\''+c.id+'\\',false)">Tirar do canal de teste</button>';
 else h+='<button class="btn" style="width:100%;background:var(--surface2);color:#f5a623;border:1px solid #5a470f" onclick="setTest(\\''+c.id+'\\',true)">Atualizar este carro para a versão de teste</button>';
 h+='<button class="btn" style="width:100%;margin-top:18px;background:transparent;border:1px solid var(--red);color:var(--red)" onclick="askDelete(\\''+c.id+'\\')">Excluir veículo</button>';
 T.teste=h;h='';
 if(c.au&&c.au.length){h+='<div class="sec-title" style="margin:16px 0 4px">Atualizações automáticas recentes</div>'+c.au.map(function(x){return '<div class="logrow"><span class="logby">'+esc(x.p)+'</span><span class="logwhen">'+x.when+'</span></div>';}).join('');}
 else if(c.vc>=14){h+='<div style="font-size:11.5px;color:var(--faint);margin-top:14px">Nenhuma atualização automática de apps registrada.</div>';}
 T.plano+=h;
 T.hist='<div id="d-log"></div>';
 // Abas: abre na última usada (fica nela depois de uma ação que reabre a ficha).
 T.bat='<div id="d-tele"></div>';
 T.diag='<div id="d-diag" style="font-size:12.5px;color:var(--faint)">Carregando…</div>';
 var TABS=[['plano','Assinatura'],['bat','Bateria'],['dono','Device Owner'],['hist','Histórico'],['diag','Diagnóstico'],['teste','Teste · Excluir']];
 if(DCAR!==c.id){DCAR=c.id;DTAB='plano';}
 if(!DTAB||!T[DTAB])DTAB='plano';
 document.getElementById('d-tabs').innerHTML=TABS.map(function(t){return '<span class="chip'+(t[0]===DTAB?' on':'')+'" data-t="'+t[0]+'" onclick="detailTab(\\''+t[0]+'\\')">'+t[1]+'</span>';}).join('');
 document.getElementById('d-actions').innerHTML=TABS.map(function(t){return '<div class="dpane" data-t="'+t[0]+'" style="display:'+(t[0]===DTAB?'block':'none')+'">'+T[t[0]]+'</div>';}).join('');
 var log=(c.log||[]).slice().reverse();var dl=document.getElementById('d-log');
 if(!log.length){dl.innerHTML='<div class="empty">Nenhuma ação ainda — registrado '+c.reg+', aguardando aprovação.</div>';}
 else{dl.innerHTML=log.map(function(e){var col=userColor(e.by);return '<div class="logrow"><span class="logact '+e.cls+'">'+e.acao+'</span><span class="logby">por <span style="color:'+col+';font-weight:650">'+e.by+'</span></span><span class="logwhen">'+e.when+'</span></div>';}).join('');}
 document.getElementById('detail').style.display='flex';planPreview();loadDiag(c.id);var te=document.getElementById('d-tele');if(te&&window.teleWidget)teleWidget(te,function(h){return api('/api/tele?id='+encodeURIComponent(c.id)+'&h='+h);},{admin:true});}
var DTAB='plano',DCAR=null;
// Diagnóstico (v131): relatórios que o carro manda — queda do app, microfone, teste de pronúncia do Hey Up.
var DIAGN={crash:['💥 Queda do app','#ef5350'],mic:['🎤 Microfone','#f2c25b'],pronuncia:['🗣 Teste de pronúncia','#2bb0a6'],info:['ℹ Info','#9aa0a6'],teste:['🧪 Teste','#4f8cff'],completo:['🧪 Diagnóstico completo','#7c5cff']},DIAGD=[];
function diagLinha(x){var n=DIAGN[x.t]||DIAGN.info;var t=String(x.text||'');var l1=t.split('\\n')[0];
 if(x.t==='teste')return l1;            /* já começa com ✅/❌ */
 if(x.t==='crash')return '❌ '+n[0]+' — '+l1;
 if(x.t==='mic')return (/LIBERADO|amostras=[1-9]/.test(t)?'✅ ':'❌ ')+n[0]+' — '+l1;
 if(x.t==='completo'){var okc=(t.match(/✅/g)||[]).length,ruc=(t.match(/❌/g)||[]).length;return '🧪 '+n[0]+' — '+okc+' ok / '+ruc+' falha';}
 return 'ℹ '+n[0]+' — '+l1;}
/* Relatório único da sessão: tudo que foi testado, em ordem, num texto só (resumo + detalhes). */
function diagRelatorio(){var it=DIAGD.slice().reverse();if(!it.length)return '';
 var car=(typeof cars!=='undefined'?cars:[]).filter(function(c){return c.id===DCAR;})[0];
 var ok=it.filter(function(x){return diagLinha(x).indexOf('✅')===0;}).length,ruim=it.filter(function(x){return diagLinha(x).indexOf('❌')===0;}).length;
 var vs=it.map(function(x){return x.vc;}).filter(Boolean);
 var h='RELATÓRIO DE TESTE — '+(car?car.nome:DCAR)+(vs.length?(' — v'+vs[vs.length-1]):'')+'\\nde '+it[0].when+' a '+it[it.length-1].when+' · '+it.length+' itens · ✅ '+ok+' · ❌ '+ruim+'\\n\\nRESUMO (em ordem):\\n';
 h+=it.map(function(x,i){return (i+1)+'. ['+String(x.when).slice(-5)+'] '+diagLinha(x);}).join('\\n');
 h+='\\n\\nDETALHES:\\n';
 h+=it.map(function(x,i){return '\\n---- '+(i+1)+'. '+(DIAGN[x.t]||DIAGN.info)[0]+' · '+x.when+(x.vc?(' · v'+x.vc):'')+' ----\\n'+x.text;}).join('\\n');
 return h;}
var DIAGTIMER=null;
function loadDiag(id){var el=document.getElementById('d-diag');if(!el)return;
 clearInterval(DIAGTIMER);
 /* atualiza sozinho a cada 10 s enquanto a ficha deste carro estiver aberta na aba Diagnóstico */
 DIAGTIMER=setInterval(function(){var d=document.getElementById('detail');if(DCAR!==id||!d||d.style.display==='none'){clearInterval(DIAGTIMER);return;}if(DTAB==='diag')loadDiag2(id,true);},10000);
 loadDiag2(id,false);}
function loadDiag2(id,quiet){var el=document.getElementById('d-diag');if(!el)return;
 api('/api/diag?id='+encodeURIComponent(id)).then(function(r){
  var novo=(r&&r.items)||[];
  if(quiet&&JSON.stringify(novo)===JSON.stringify(DIAGD))return;   /* nada mudou: não redesenha */
  DIAGD=novo;
  if(!DIAGD.length){el.innerHTML='<div class="empty">Nenhum relatório ainda. Tudo que for testado no carro aparece aqui (câmeras, microfone, comandos, Hey Up, quedas) e a lista se atualiza sozinha.</div>';return;}
  var rel=diagRelatorio();
  el.innerHTML='<div style="border:1px solid #2f4f8f;border-radius:10px;padding:10px 12px;margin-bottom:12px">'+
   '<div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:6px;flex-wrap:wrap"><b style="color:#4f8cff">📋 Relatório único da sessão</b><span style="color:var(--faint);font-size:11.5px">atualiza sozinho a cada 10 s</span></div>'+
   '<div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:8px"><button class="btn" style="background:#2f4f8f;color:#fff;border:0;padding:8px 14px" onclick="copyRel(this)">Copiar relatório</button>'+
   '<button class="btn" style="background:var(--surface2);color:var(--muted);border:1px solid var(--border);padding:6px 12px" onclick="loadDiag2(\\''+id+'\\',false)">Atualizar</button>'+
   '<button class="btn" style="background:transparent;color:var(--red);border:1px solid var(--red);padding:6px 12px" onclick="clearDiag(\\''+id+'\\')">Limpar (nova sessão)</button></div>'+
   '<pre style="white-space:pre-wrap;word-break:break-word;margin:0;font-size:12px;line-height:1.45;max-height:260px;overflow:auto;color:var(--text)">'+esc(rel.split('\\n\\nDETALHES:')[0])+'</pre></div>'+
   '<div class="sec-title" style="margin:4px 0 6px">Itens (mais recente primeiro)</div>'+
   DIAGD.map(function(x,i){var n=DIAGN[x.t]||DIAGN.info;return '<div style="border:1px solid var(--border);border-radius:10px;padding:10px 12px;margin-bottom:10px">'+
    '<div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:6px"><b style="color:'+n[1]+'">'+n[0]+'</b><span style="color:var(--faint)">'+esc(x.when)+(x.vc?(' · v'+x.vc):'')+'</span></div>'+
    '<pre style="white-space:pre-wrap;word-break:break-word;margin:0;font-size:12px;line-height:1.45;max-height:220px;overflow:auto;color:var(--text)">'+esc(x.text)+'</pre>'+
    '<button class="btn" style="margin-top:8px;background:var(--surface2);color:var(--text);border:1px solid var(--border);padding:6px 12px" onclick="copyDiag('+i+',this)">Copiar</button></div>';}).join('');
 }).catch(function(){if(!quiet)el.textContent='Não consegui carregar os relatórios.';});}
function copyRel(b){var t=diagRelatorio();if(!t)return;
 var ok=function(){b.textContent='Copiado ✓';setTimeout(function(){b.textContent='Copiar relatório';},1500);};
 if(navigator.clipboard&&navigator.clipboard.writeText)navigator.clipboard.writeText(t).then(ok,function(){fallbackCopy(t);ok();});else{fallbackCopy(t);ok();}}
function copyDiag(i,b){var x=DIAGD[i];if(!x)return;var t=(DIAGN[x.t]||DIAGN.info)[0]+' · '+x.when+(x.vc?(' · v'+x.vc):'')+'\\n'+x.text;
 var ok=function(){b.textContent='Copiado ✓';setTimeout(function(){b.textContent='Copiar';},1500);};
 if(navigator.clipboard&&navigator.clipboard.writeText)navigator.clipboard.writeText(t).then(ok,function(){fallbackCopy(t);ok();});else{fallbackCopy(t);ok();}}
function fallbackCopy(t){var a=document.createElement('textarea');a.value=t;document.body.appendChild(a);a.select();try{document.execCommand('copy');}catch(e){}document.body.removeChild(a);}
function clearDiag(id){if(!confirm('Apagar os relatórios deste veículo e começar uma nova sessão de teste?'))return;api('/api/diag-clear',{method:'POST',body:{id:id}}).then(function(){loadDiag(id);});}
function detailTab(t){DTAB=t;document.querySelectorAll('#d-tabs .chip').forEach(function(x){x.classList.toggle('on',x.getAttribute('data-t')===t);});
 document.querySelectorAll('#d-actions .dpane').forEach(function(x){x.style.display=x.getAttribute('data-t')===t?'block':'none';});}
function closeDetail(){document.getElementById('detail').style.display='none';if(doWatch){clearInterval(doWatch);doWatch=null;}}
function allowRemoval(id){api('/api/allow-removal',{method:'POST',body:{id:id}}).then(function(){toast('Remoção de Device Owner autorizada');loadCars();closeDetail();}).catch(function(){});}
function setTest(id,on){api('/api/set-test',{method:'POST',body:{id:id,on:on}}).then(function(){toast(on?'Canal de teste ativado — o carro atualiza no próximo ping':'Canal de teste desativado');loadCars();var d=document.getElementById('detail');if(d&&d.style.display==='flex')setTimeout(function(){openDetail(id);},500);}).catch(function(){toast('Falha ao alterar o canal');});}
var doWatch=null,doTicks=0;
function setDo(id){api('/api/set-do',{method:'POST',body:{id:id}}).then(function(){toast('Comando enviado — aguardando o carro');watchDo(id);}).catch(function(){toast('Falha ao enviar o comando');});}
function removeDo(id){
 if(!confirm('Remover o Device Owner do Upgrade Lab neste carro?\\n\\nIsso tira os poderes do nosso app (instalação silenciosa, permissões). Use quando for passar o carro pro JConfig.'))return;
 api('/api/remove-do',{method:'POST',body:{id:id}}).then(function(){toast('Comando enviado — aguardando o carro');
  var n=0;var iv=setInterval(function(){n++;
   api('/api/cars').then(function(res){cars=res.cars||[];latest=res.latest||0;testLatest=res.testLatest||0;render();
    var c=cars.filter(function(x){return x.id===id;})[0];
    if(document.getElementById('detail').style.display==='flex')openDetail(id);
    if(!c||c.deviceOwner===false||(c.cmdPending!=='remove-do'&&n>2)||n>45){clearInterval(iv);
     if(c&&c.deviceOwner===false)toast('Device Owner removido ✓');}
   }).catch(function(){});
  },4000);
 }).catch(function(){toast('Falha ao enviar o comando');});
}
function enableAutostart(id){api('/api/enable-autostart',{method:'POST',body:{id:id}}).then(function(){toast('Comando enviado — o carro vai religar o início automático');loadCars();var d=document.getElementById('detail');if(d&&d.style.display==='flex')setTimeout(function(){openDetail(id);},500);}).catch(function(){toast('Falha ao enviar o comando');});}
/* Acompanha em tempo real até o carro aplicar (ou o comando expirar). O carro pega no próximo ping (até ~30s). */
function watchDo(id){ if(doWatch){clearInterval(doWatch);} doTicks=0;
 var tick=function(){ doTicks++;
  api('/api/cars').then(function(res){ cars=res.cars||[]; latest=res.latest||0; testLatest=res.testLatest||0; render();
   var c=cars.filter(function(x){return x.id===id;})[0];
   if(document.getElementById('detail').style.display==='flex') openDetail(id);
   var done = !c || c.deviceOwner===true || (c.cmdPending!=='set-do' && doTicks>2);
   if(done || doTicks>45){ clearInterval(doWatch); doWatch=null;
     if(c&&c.deviceOwner===true) toast('Device Owner ativo ✓');
     else if(c&&c.cmdPending!=='set-do'&&doTicks>2) toast('O carro não conseguiu setar o Device Owner'); }
  }).catch(function(){}); };
 tick(); doWatch=setInterval(tick,4000);
}
var chosenPlan='basico'; var chosenGrupo='byd_simples';
function planPicker(sel){var o=[['basico','Básico'],['intermediario','Intermediário'],['premium','Premium']];
 var h='<div class="sec-title" style="margin:2px 0 8px">Plano da loja</div><div id="planpick" style="display:flex;gap:8px;margin-bottom:14px">';
 for(var i=0;i<o.length;i++){h+='<button class="planbtn'+(o[i][0]===sel?' on':'')+'" data-plan="'+o[i][0]+'" onclick="pickPlan(this)">'+o[i][1]+'</button>';}
 return h+'</div>';}
function pickPlan(el){chosenPlan=el.dataset.plan;var b=document.querySelectorAll('#planpick .planbtn');for(var i=0;i<b.length;i++)b[i].classList.remove('on');el.classList.add('on');planPreview();}
function groupPicker(sel){var o=[['byd_simples','Simples'],['byd_google','Google']];
 var h='<div class="sec-title" style="margin:2px 0 8px">Pacote (Song/Yuan)</div><div id="grppick" style="display:flex;gap:8px;margin-bottom:14px">';
 for(var i=0;i<o.length;i++){h+='<button class="planbtn'+(o[i][0]===sel?' on':'')+'" data-grp="'+o[i][0]+'" onclick="pickGrupo(this)">'+o[i][1]+'</button>';}
 return h+'</div>';}
function pickGrupo(el){chosenGrupo=el.dataset.grp;var b=document.querySelectorAll('#grppick .planbtn');for(var i=0;i<b.length;i++)b[i].classList.remove('on');el.classList.add('on');planPreview();}
/* prévia dos apps que o carro vai ver com o plano/pacote escolhidos (mesma regra do app no carro) */
var PREV_CAT=null,PREV_AT=0;
function planRank(p){return p==='premium'?3:(p==='intermediario'?2:1);}
function planPreview(){var box=document.getElementById('plan-prev');if(!box)return;
 var go=function(){var apps=(PREV_CAT&&PREV_CAT.apps)||[];
  var vis=apps.filter(function(a){var g=a.grupos||[];return (!g.length||g.indexOf(chosenGrupo)>=0)&&planRank(a.plano||'basico')<=planRank(chosenPlan);});
  var lower=chosenPlan==='basico'?null:(chosenPlan==='premium'?'intermediario':'basico');
  var h='<div style="font-size:11.5px;color:var(--faint);margin-bottom:6px">'+vis.length+' apps em '+planName(chosenPlan)+' · '+grupoName(chosenGrupo)+(lower?' — <span style="color:var(--accent)">destacados</span> = só a partir deste plano':'')+'</div><div style="display:flex;flex-wrap:wrap;gap:5px">';
  h+=vis.map(function(a){var own=lower&&planRank(a.plano||'basico')===planRank(chosenPlan);
   return '<span style="display:inline-flex;align-items:center;gap:5px;font-size:11.5px;padding:3px 8px 3px 4px;border-radius:999px;border:1px solid '+(own?'var(--accent)':'var(--border)')+';background:'+(own?'#0f2b29':'var(--bg2)')+';color:'+(own?'var(--text)':'var(--muted)')+'">'
    +(a.icon?'<img src="'+esc(a.icon)+'" alt="" style="width:16px;height:16px;border-radius:4px;object-fit:contain">':'')+esc(a.name)+'</span>';}).join('');
  box.innerHTML=h+(vis.length?'':'<span style="font-size:12px;color:var(--faint)">Nenhum app neste plano/pacote.</span>')+'</div>';};
 if(PREV_CAT&&Date.now()-PREV_AT<60000){go();return;}
 box.innerHTML='<div style="font-size:11.5px;color:var(--faint)">Carregando apps do plano…</div>';
 fetch('/catalog.json',{cache:'no-store'}).then(function(r){return r.json();}).then(function(j){PREV_CAT=j;PREV_AT=Date.now();go();}).catch(function(){box.innerHTML='';});}
function activate(id){var pl=chosenPlan,gr=chosenGrupo;api('/api/approve',{method:'POST',body:{id:id,plan:pl,grupo:gr}}).then(function(){toast('✓ Ativo · '+planName(pl)+' · '+grupoName(gr));for(var i=0;i<cars.length;i++){if(cars[i].id===id){cars[i].status='active';cars[i].plan=pl;cars[i].grupo=gr;cars[i].wipe=false;}}closeDetail();render();}).catch(function(){});}
function askDelete(id){var c=cars.filter(function(x){return x.id===id;})[0];
 if(!confirm('Excluir o veículo "'+(c?c.nome:id)+'"?\\n\\nEle sai do painel e, ao abrir o app, o cliente volta para a tela de escolher modelo e nome para solicitar acesso novamente.'))return;
 api('/api/delete',{method:'POST',body:{id:id}}).then(function(){toast('Veículo excluído');closeDetail();loadCars();}).catch(function(){});}
/* ---------- arquivos (R2) ---------- */
var CHUNK=50*1024*1024;
var FREE_BYTES=10*1024*1024*1024,usedKeys=null;
/* chaves usadas pela loja: catálogo do painel (R2) + catálogo antigo do GitHub (carros na v12) */
function catKeys(cat,set){(cat&&cat.apps||[]).forEach(function(a){[a.url,a.url_a9,a.icon,a.lock_url].forEach(function(u){var k=urlKey(u);if(k)set[k]=1;});
 (a.extras||[]).forEach(function(x){var k=urlKey(x.url);if(k)set[k]=1;});});}
function loadUsed(){var set={};
 var p1=api('/api/catalog').then(function(r){catKeys(r.catalog,set);});
 var p2=fetch('https://raw.githubusercontent.com/Eulernote/Unlock_BYD/main/catalog.json',{cache:'no-store'}).then(function(r){return r.ok?r.json():null;}).then(function(j){if(j)catKeys(j,set);}).catch(function(){});
 return Promise.all([p1,p2]).then(function(){usedKeys=set;return set;});}
function isSystemKey(k){return k==='catalog.json'||k==='app_version.json'||k.indexOf('app/')===0||k.indexOf('backups/')===0;}
function isUnused(f){return usedKeys&&!isSystemKey(f.key)&&!usedKeys[f.key];}
function renderSummary(){var total=files.reduce(function(a,f){return a+f.size;},0);var pct=Math.min(100,Math.round(total*100/FREE_BYTES));
 var un=files.filter(isUnused);var unSize=un.reduce(function(a,f){return a+f.size;},0);
 var col=pct>=90?'var(--red)':(pct>=70?'var(--amber)':'var(--accent)');
 var h='<div class="fnote" style="margin-bottom:12px"><div style="display:flex;justify-content:space-between;gap:10px;flex-wrap:wrap"><b style="color:var(--text)">'+fmtSize(total)+' usados</b><span>de 10 GB grátis · '+pct+'%'+(total>FREE_BYTES?' · acima do grátis: ~US$ '+((total-FREE_BYTES)/1073741824*0.015).toFixed(2)+'/mês':'')+'</span></div>'
  +'<div style="height:8px;background:var(--surface2);border-radius:99px;overflow:hidden;margin-top:8px"><div style="height:100%;width:'+pct+'%;background:'+col+'"></div></div>';
 if(usedKeys===null)h+='<div style="margin-top:10px">Verificando quais arquivos a loja usa…</div>';
 else if(un.length)h+='<div style="margin-top:10px;display:flex;gap:10px;align-items:center;flex-wrap:wrap"><span style="color:#f2c25b"><b>'+un.length+' arquivo'+(un.length>1?'s':'')+' sem uso</b> ('+fmtSize(unSize)+') — não aparecem em nenhum app da loja.</span>'
  +'<button class="fbtn del" onclick="delUnused()">Apagar arquivos sem uso</button></div>';
 else h+='<div style="margin-top:10px;color:var(--green)">✓ Nenhum arquivo sem uso.</div>';
 document.getElementById('st-sum').innerHTML=h+'</div>';}
function delUnused(){var un=files.filter(isUnused);if(!un.length)return;var size=un.reduce(function(a,f){return a+f.size;},0);
 if(!confirm('Apagar '+un.length+' arquivo(s) sem uso ('+fmtSize(size)+')?\\n\\n'+un.slice(0,15).map(function(f){return '• '+f.key;}).join('\\n')+(un.length>15?'\\n…':'')+'\\n\\nNenhum app da loja usa esses arquivos.'))return;
 var i=0;function next(){if(i>=un.length)return Promise.resolve();var f=un[i++];return api('/api/files/delete',{method:'POST',body:{key:f.key}}).then(next);}
 next().then(function(){toast('Arquivos sem uso apagados');}).catch(function(){toast('Alguns arquivos não foram apagados');}).then(loadFiles);}
var fTab='apps';
var FTABS=[['apps','Apps','apps/','APKs e XAPKs que aparecem na loja. Depois de enviar, copie o link e cole no catálogo.'],
 ['extras','Extras','extras/','Discos, OBB e pastas data dos jogos. Use uma pasta por jogo (ex.: re4).'],
 ['icons','Ícones','icons/','Ícones dos apps (PNG).'],
 ['app','App Upgrade Lab','app/',''],
 ['outros','Catálogo e outros','','']];
function tabOf(k){if(k.indexOf('apps/')===0)return 'apps';if(k.indexOf('extras/')===0)return 'extras';if(k.indexOf('icons/')===0)return 'icons';
 if(k.indexOf('app/')===0||k==='app_version.json')return 'app';return 'outros';}
function tabInfo(t){for(var i=0;i<FTABS.length;i++)if(FTABS[i][0]===t)return FTABS[i];return FTABS[0];}
function setFTab(t){fTab=t;document.getElementById('f-q').value='';renderFiles();}
function fmtSize(n){if(n>=1073741824)return (n/1073741824).toFixed(2)+' GB';if(n>=1048576)return (n/1048576).toFixed(1)+' MB';return Math.max(1,Math.round(n/1024))+' KB';}
function esc(s){return String(s).replace(/[&<>"']/g,function(ch){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[ch];});}
function fileUrl(k){return location.origin+'/f/'+k.split('/').map(encodeURIComponent).join('/');}
function openFiles(){document.getElementById('files').style.display='flex';loadFiles();}
function closeFiles(){if(uploading&&!confirm('Há um envio em andamento. Fechar mesmo assim? (o envio continua enquanto esta aba estiver aberta)'))return;document.getElementById('files').style.display='none';}
function loadFiles(){usedKeys=null;api('/api/files').then(function(r){files=r.files||[];renderFiles();return loadUsed();}).then(function(){renderFiles();}).catch(function(){document.getElementById('f-list').innerHTML='<div class="empty">Não consegui listar os arquivos.</div>';});}
function fileRow(f,shown){var un=isUnused(f);
 return '<div class="frow"><div class="fk">'+esc(shown)+(un?' <span class="pbadge" style="color:#f2c25b;background:#f5a62322">sem uso</span>':'')+'</div><div class="fs">'+fmtSize(f.size)+' · '+f.uploaded+'</div>'
  +'<button class="fbtn" data-k="'+esc(f.key)+'" onclick="copyLink(this.dataset.k)">Copiar link</button>'
  +(un?'<button class="fbtn del" data-k="'+esc(f.key)+'" onclick="delFile(this.dataset.k)">Excluir</button>':'')+'</div>';}
function renderFiles(){var q=(document.getElementById('f-q').value||'').toLowerCase();var info=tabInfo(fTab);renderSummary();
 // abas com contagem
 var th='';for(var i=0;i<FTABS.length;i++){var t=FTABS[i];var n=files.filter(function(f){return tabOf(f.key)===t[0];}).length;
  th+='<div class="chip'+(t[0]===fTab?' on':'')+'" onclick="setFTab(\\''+t[0]+'\\')">'+t[1]+'<span class="ct">'+n+'</span></div>';}
 document.getElementById('f-tabs').innerHTML=th;
 // envio: só nas abas Apps, Extras e Ícones (App e Catálogo são publicados pelo GitHub)
 var managed=(fTab==='app'||fTab==='outros');
 document.getElementById('up-box').style.display='none';   // envio agora só pela aba Loja
 document.getElementById('up-sub').style.display=fTab==='extras'?'':'none';
 document.getElementById('up-title').textContent='Enviar para '+info[1]+(info[3]?' — '+info[3]:'');
 var note=document.getElementById('f-note');
 if(!managed){note.style.display='block';note.innerHTML='Só arquivos <b>sem uso</b> podem ser excluídos aqui. Para trocar ou tirar arquivos de um app, use a aba <b>Loja</b>.';}
 else if(managed){note.style.display='block';note.innerHTML=fTab==='app'?'O APK do Upgrade Lab e o <b>app_version.json</b> são publicados automaticamente pelo GitHub (pasta <b>dist/</b> e arquivo <b>app_version.json</b> do repositório). Não envie por aqui.'
  :'O <b>catalog.json</b> é editado pela aba <b>Loja</b> do painel (cada salvamento guarda uma cópia em <b>backups/</b>). Não envie por aqui.';}else note.style.display='none';
 var all=files.filter(function(f){return tabOf(f.key)===fTab;});
 var rows=all.filter(function(f){return !q||f.key.toLowerCase().indexOf(q)>=0;});
 var total=all.reduce(function(a,f){return a+f.size;},0);
 var h='<div style="font-size:12px;color:var(--faint);margin:4px 0 6px">'+all.length+' arquivo'+(all.length===1?'':'s')+' · '+fmtSize(total)+'</div>';
 if(!rows.length){document.getElementById('f-list').innerHTML=h+'<div class="empty">Nenhum arquivo nesta seção.</div>';return;}
 var pre=info[2];
 if(fTab==='extras'){ // agrupa por pasta do jogo
  var groups={},order=[];rows.forEach(function(f){var rest=f.key.slice(pre.length);var g=rest.indexOf('/')>=0?rest.split('/')[0]:'(sem pasta)';if(!groups[g]){groups[g]=[];order.push(g);}groups[g].push(f);});
  order.sort();order.forEach(function(g){h+='<div class="fgrp">'+esc(g)+'</div>';groups[g].forEach(function(f){var rest=f.key.slice(pre.length);h+=fileRow(f,g==='(sem pasta)'?rest:rest.slice(g.length+1));});});
 } else h+=rows.map(function(f){return fileRow(f,pre&&f.key.indexOf(pre)===0?f.key.slice(pre.length):f.key);}).join('');
 document.getElementById('f-list').innerHTML=h;}
function copyLink(k){var u=fileUrl(k);try{navigator.clipboard.writeText(u).then(function(){toast('Link copiado');},function(){prompt('Copie o link:',u);});}catch(e){prompt('Copie o link:',u);}}
function delFile(k){if(!confirm('Excluir "'+k+'" do R2?\\n\\nCarros que ainda apontam para este arquivo não vão conseguir baixá-lo.'))return;
 api('/api/files/delete',{method:'POST',body:{key:k}}).then(function(){toast('Arquivo excluído');loadFiles();}).catch(function(){});}
var upTarget='up';
function upMsg(t){document.getElementById(upTarget+'-msg').textContent=t;}
function upBar(p){var b=document.getElementById(upTarget+'-bar');b.style.display=p==null?'none':'block';b.firstChild.style.width=(p||0)+'%';}
var pendingUp=null; // envio interrompido que pode ser retomado {key,uploadId,parts,size,name}
function putPart(key,uploadId,n,blob){return fetch('/api/files/mpu/part?key='+encodeURIComponent(key)+'&uploadId='+encodeURIComponent(uploadId)+'&n='+n,{method:'PUT',headers:{'Authorization':'Bearer '+TOKEN},body:blob})
 .then(function(r){if(r.status===401){var e=new Error('sessão expirada');e.unauth=true;throw e;}if(!r.ok)throw new Error('parte '+n+' falhou ('+r.status+')');grabToken(r);return r.json();});}
function uploadOne(file,key,idx,count){var parts=[],uploadId=null,total=Math.max(1,Math.ceil(file.size/CHUNK)),n=0;
 var resume=pendingUp&&pendingUp.key===key&&pendingUp.size===file.size&&pendingUp.name===file.name;
 var begin;
 if(resume){uploadId=pendingUp.uploadId;parts=pendingUp.parts.slice();n=parts.length;begin=Promise.resolve();upMsg('Retomando '+file.name+' a partir da parte '+(n+1)+'/'+total+'…');}
 else{if(pendingUp){api('/api/files/mpu/abort',{method:'POST',body:{key:pendingUp.key,uploadId:pendingUp.uploadId}}).catch(function(){});pendingUp=null;}
  begin=api('/api/files/mpu/start',{method:'POST',body:{key:key}}).then(function(r){if(!r.uploadId)throw new Error(r.error||'não iniciou');uploadId=r.uploadId;});}
 return begin.then(function(){
  function next(){if(n>=total)return Promise.resolve();var pn=n+1;var start=(pn-1)*CHUNK;var blob=file.slice(start,Math.min(file.size,start+CHUNK));
   var tries=0;function attempt(){return putPart(key,uploadId,pn,blob).catch(function(e){if(!e.unauth&&++tries<4)return new Promise(function(ok){setTimeout(ok,3000*tries);}).then(attempt);throw e;});}
   return attempt().then(function(p){parts.push(p);n=pn;upMsg('Enviando '+idx+'/'+count+': '+file.name+' — parte '+n+'/'+total);upBar(Math.round(n*100/total));return next();});}
  return next();}).then(function(){return api('/api/files/mpu/complete',{method:'POST',body:{key:key,uploadId:uploadId,parts:parts}});})
 .then(function(r){if(!r.ok)throw new Error(r.error||'falhou ao concluir');pendingUp=null;return r;})
 .catch(function(e){
  // Não descarta o que já foi enviado: guarda pra continuar de onde parou.
  if(uploadId)pendingUp={key:key,uploadId:uploadId,parts:parts,size:file.size,name:file.name};
  var m=(e&&e.message?e.message:String(e));
  if(e&&e.unauth){doLogout();m='sua sessão expirou na parte '+(n+1)+'. Entre de novo, escolha o MESMO arquivo e toque em Enviar: continua de onde parou.';}
  else m=m+'. Escolha o MESMO arquivo e toque em Enviar de novo: continua da parte '+(n+1)+'.';
  var err=new Error(m);err.keep=true;throw err;});}
function startUpload(){if(uploading)return;var inp=document.getElementById('up-file');var list=Array.prototype.slice.call(inp.files||[]);
 if(!list.length){toast('Escolha um ou mais arquivos');return;}
 var dir=tabInfo(fTab)[2];var sub=fTab==='extras'?(document.getElementById('up-sub').value||'').trim().replace(/^\\/+|\\/+$/g,''):'';
 if(fTab==='extras'&&!sub){toast('Digite a pasta do jogo (ex.: re4)');return;}
 var prefix=dir+(sub?sub+'/':'');uploading=true;document.getElementById('up-go').disabled=true;upBar(0);
 var i=0;function go(){if(i>=list.length)return Promise.resolve();var f=list[i++];return uploadOne(f,prefix+f.name,i,list.length).then(go);}
 go().then(function(){upMsg('✓ Envio concluído ('+list.length+' arquivo'+(list.length>1?'s':'')+').');toast('Envio concluído');inp.value='';})
 .catch(function(e){upMsg('✕ Falha no envio: '+(e&&e.message?e.message:e));})
 .then(function(){uploading=false;document.getElementById('up-go').disabled=false;upBar(null);loadFiles();});}
window.addEventListener('beforeunload',function(e){if(uploading){e.preventDefault();e.returnValue='';}});
/* ---------- aba Loja (catálogo) ---------- */
var CAT=null,CAT_ETAG=null,catEditIdx=-1,catSaving=false,catAutoIcon=null;
var GRUPOS=[['byd_simples','BYD Simples'],['byd_google','BYD Google'],['chery','Chery'],['geely','Geely']];
var PLANOS=[['basico','Básico'],['intermediario','Intermediário'],['premium','Premium']];
function catMsg(t){document.getElementById('cat-msg').textContent=t||'';}
function openCat(){document.getElementById('cat').style.display='flex';catMsg('');catLoad();}
function closeCat(){if(catSaving&&!confirm('Há um envio em andamento. Fechar mesmo assim?'))return;document.getElementById('cat').style.display='none';}
function catLoad(){document.getElementById('cat-body').innerHTML='<div class="empty">Carregando…</div>';
 return api('/api/catalog').then(function(r){if(r.error)throw new Error(r.error);CAT=r.catalog||{apps:[]};if(!CAT.apps)CAT.apps=[];CAT_ETAG=r.etag;catList();}).catch(function(e){document.getElementById('cat-body').innerHTML='<div class="empty">Não consegui carregar o catálogo: '+esc(e.message||e)+'</div>';});}
/* tamanho aproximado de cada app (APK + extras), pelo tamanho dos arquivos no R2 */
function fillSizes(){return api('/api/files').then(function(r){var sz={};(r.files||[]).forEach(function(f){sz[f.key]=f.size;});
 (CAT.apps||[]).forEach(function(a){var t=0,ok=true;[a.url].concat((a.extras||[]).map(function(x){return x.url;})).forEach(function(u){var k=urlKey(u);if(k&&sz[k]!=null)t+=sz[k];else ok=false;});
  if(t>0&&ok)a.tamanho=t;else if(t>0&&!a.tamanho)a.tamanho=t;});}).catch(function(){});}
function catSave(){return fillSizes().then(function(){return api('/api/catalog',{method:'PUT',body:{catalog:CAT,etag:CAT_ETAG}});}).then(function(r){
  if(r.error==='conflict')throw new Error('outra pessoa salvou o catálogo agora há pouco. Abra a Loja de novo e refaça a alteração.');
  if(r.error)throw new Error(r.error);CAT_ETAG=r.etag;return r;});}
function keyUrl(k){return location.origin+'/f/'+k.split('/').map(encodeURIComponent).join('/');}
function urlKey(u){var i=(u||'').indexOf('/f/');if(i<0)return '';var r=u.slice(i+3).split('?')[0].split('#')[0];try{return decodeURIComponent(r);}catch(e){return '';}}
function catList(){document.getElementById('cat-title').textContent='Loja (catálogo)';catEditIdx=-1;
 var apps=CAT.apps;var h='<div style="display:flex;gap:8px;margin-bottom:6px;flex-wrap:wrap"><button class="btn btn-approve" onclick="catEdit(-1)">+ Novo app</button>'
  +'<input type="text" id="cat-q" placeholder="Filtrar..." oninput="catRows()" style="flex:1;min-width:150px;background:var(--bg2);border:1px solid var(--border);color:var(--text);padding:9px 11px;border-radius:9px;font-size:13px"></div><div id="cat-rows"></div>';
 document.getElementById('cat-body').innerHTML=h;catRows();}
function catRows(){var q=((document.getElementById('cat-q')||{}).value||'').toLowerCase();var apps=CAT.apps;var h='<div style="font-size:12px;color:var(--faint);margin:6px 0">'+apps.length+' apps na loja</div>';
 apps.forEach(function(a,i){if(q&&(a.name+' '+a.package).toLowerCase().indexOf(q)<0)return;
  var gs=(a.grupos||[]).map(function(g){return grupoBadge(g);}).join(' ');
  h+='<div class="crow">'+(a.icon?'<img src="'+esc(a.icon)+'" alt="">':'<div class="cicon"></div>')
   +'<div class="cn"><b>'+esc(a.name)+'</b><div>'+planBadge(a.plano||'basico')+' '+gs+' <span>build '+(a.build||0)+'</span>'+(a.tamanho?' <span>· ~'+fmtSize(a.tamanho)+'</span>':'')+((a.extras&&a.extras.length)?' <span>· '+a.extras.length+' extra(s)</span>':'')+(a.tutorial?' <span>· tutorial</span>':'')+(a.lock_url?' <span>· instalador do Android</span>':'')+'</div></div>'
   +'<button class="fbtn" onclick="catMove('+i+',-1)" title="Subir">↑</button><button class="fbtn" onclick="catMove('+i+',1)" title="Descer">↓</button>'
   +'<button class="fbtn" onclick="catEdit('+i+')">Editar</button><button class="fbtn del" onclick="catDel('+i+')">Excluir</button></div>';});
 document.getElementById('cat-rows').innerHTML=h;}
function catMove(i,d){var j=i+d;var a=CAT.apps;if(j<0||j>=a.length)return;var t=a[i];a[i]=a[j];a[j]=t;catRows();
 catSave().then(function(){toast('Ordem salva');}).catch(function(e){toast('Falhou: '+e.message);catLoad();});}
function catDel(i){var a=CAT.apps[i];if(!confirm('Tirar "'+a.name+'" da loja?\\n\\nOs carros que já instalaram continuam com ele. Os arquivos continuam na aba Arquivos.'))return;
 CAT.apps.splice(i,1);catSave().then(function(){toast('Removido da loja');catRows();}).catch(function(e){toast('Falhou: '+e.message);catLoad();});}
function catEdit(i){catEditIdx=i;catAutoIcon=null;var a=i>=0?CAT.apps[i]:{name:'',package:'',url:'',icon:'',desc:'',plano:'basico',grupos:['byd_simples','byd_google','chery','geely'],build:1,extras:[],tutorial:''};
 document.getElementById('cat-title').textContent=i>=0?('Editar: '+a.name):'Novo app';catMsg('');
 var gr=a.grupos||[];var ex=a.extras||[];
 var h='<div class="cf">';
 if(a.lock_url)h+='<div class="fnote">Este é o <b>instalador do Android</b> (Unlock). Ao travar um carro, ele é trocado automaticamente pelo instalador da BYD. Pode editar nome, descrição, plano e grupos.</div>';
 h+='<label>Arquivo do app (APK / XAPK)</label><div class="box">'+(a.url?'<div class="hint" style="margin:0 0 8px">Atual: <b>'+esc(urlKey(a.url)||a.url)+'</b> — envie outro só se for trocar a versão.</div>':'')
  +'<input type="file" id="cf-apk" accept=".apk,.xapk,.apks" onchange="catPickApk()" style="font-size:12.5px;color:var(--muted)"><div class="hint" id="cf-apk-info"></div></div>';
 if(!a.lock_url)h+='<label>APK para Android 9 ou menor (opcional — ex.: Geely)</label><div class="box">'+(a.url_a9?'<div class="hint" style="margin:0 0 8px">Atual: <b>'+esc(urlKey(a.url_a9)||a.url_a9)+'</b> <span class="chk"><input type="checkbox" id="cf-a9del">remover</span></div>':'')
  +'<input type="file" id="cf-apk9" accept=".apk" style="font-size:12.5px;color:var(--muted)"><div class="hint">Mesmo pacote, versão mais antiga. Carros com Android 9 ou menor (app v229+) baixam este no lugar do principal.</div></div>';
 h+='<div class="row2"><div><label>Nome na loja *</label><input type="text" id="cf-name" value="'+esc(a.name)+'"></div>'
  +'<div><label>Pacote *</label><input type="text" id="cf-pkg" value="'+esc(a.package)+'" placeholder="preenchido sozinho ao escolher o APK"'+(i>=0?' readonly style="opacity:.7"':'')+'></div></div>';
 h+='<label>Descrição</label><input type="text" id="cf-desc" value="'+esc(a.desc||'')+'">';
 h+='<div class="row2"><div><label>Plano</label><select id="cf-plano">'+PLANOS.map(function(p){return '<option value="'+p[0]+'"'+((a.plano||'basico')===p[0]?' selected':'')+'>'+p[1]+'</option>';}).join('')+'</select></div>'
  +'<div><label>Grupos (quais carros veem)</label><div style="padding-top:6px">'+GRUPOS.map(function(g){return '<span class="chk"><input type="checkbox" class="cf-g" value="'+g[0]+'"'+(gr.indexOf(g[0])>=0?' checked':'')+'>'+g[1]+'</span>';}).join('')+'</div></div></div>';
 h+='<label>Ícone</label><div class="box" style="display:flex;gap:12px;align-items:center;flex-wrap:wrap">'+(a.icon?'<img class="cicon" id="cf-icon-prev" src="'+esc(a.icon)+'" alt="">':'<img class="cicon" id="cf-icon-prev" alt="" style="display:none"><div class="cicon" id="cf-icon-none"></div>')
  +'<div style="flex:1;min-width:180px"><div class="hint" id="cf-icon-info" style="margin:0">'+(a.icon?'Ícone atual. ':'')+'O ícone é tirado do próprio APK ao escolher o arquivo.</div>'
  +'<a href="#" id="cf-icon-link" style="font-size:12px;color:var(--accent)" onclick="document.getElementById(\\'cf-icon\\').style.display=\\'block\\';this.style.display=\\'none\\';return false;">usar outro ícone</a>'
  +'<input type="file" id="cf-icon" accept="image/png,image/jpeg,image/webp" style="display:none;font-size:12.5px;color:var(--muted);margin-top:6px"></div></div>';
 h+='<label>Arquivos extras (discos, OBB, data)</label><div class="box">';
 if(ex.length){h+=ex.map(function(x,k){var d=(x.destino||'download');var where=d==='obb'?'Android/obb':d==='data'?'Android/data':d==='download_zip'?('Download/'+esc(x.pasta||'')+' (extraído)'):d==='raiz'?'raiz do aparelho (extraído)':('Download/'+esc(x.pasta||''));return '<div class="frow"><div class="fk">'+esc(x.nome)+' <span style="color:var(--faint)">→ '+where+'</span></div><span class="chk" style="margin:0"><input type="checkbox" class="cf-exdel" value="'+k+'">remover</span></div>';}).join('');}
 else h+='<div class="hint" style="margin:0 0 6px">Nenhum.</div>';
 h+='<div style="margin-top:8px"><input type="file" id="cf-extras" multiple style="font-size:12.5px;color:var(--muted)"></div>'
  +'<div class="row2" style="margin-top:8px"><div><select id="cf-dest"><option value="download">Destino: pasta Download (discos etc.)</option><option value="raiz">Destino: raiz do aparelho — extrair .zip (ex.: /sdcard/nfsu2) (carro v68+)</option><option value="download_zip">Destino: pasta Download — extrair .zip (carro v67+)</option><option value="obb">Destino: OBB (Android/obb/pacote)</option><option value="data">Destino: Data (Android/data/pacote) — .zip</option></select></div>'
  +'<div><input type="text" id="cf-pasta" placeholder="Pasta dentro de Download (ex.: Resident Evil 4)" value="'+esc((ex[0]&&ex[0].pasta)||a.name||'')+'"></div></div>'
  +'<div class="hint">Baixados no carro antes do APK. <b>OBB</b>: o arquivo .obb (ou .zip). <b>Data</b>: a pasta do jogo compactada em .zip. <b>Raiz — extrair .zip</b>: as pastas de dentro do .zip vão para a memória principal (ex.: zip com a pasta nfsu2 → /sdcard/nfsu2); ao desinstalar, o carro apaga só essas pastas. <b>Download — extrair .zip</b>: o carro descompacta em Download/&lt;pasta&gt; (se o .zip tiver uma única pasta por fora, o conteúdo dela vai direto para Download/&lt;pasta&gt;). Android 10 coloca direto na pasta certa; nos outros, quando o Android não deixa, vai para Download/&lt;pasta&gt;/&lt;pacote&gt; e o carro mostra como mover. Para enviar extras de destinos diferentes, salve um destino de cada vez.</div></div>';
 h+='<label>Tutorial (aparece ao tocar no nome do app)</label><textarea id="cf-tut" placeholder="Opcional — para jogos com instalação mais complexa">'+esc(a.tutorial||'')+'</textarea>';
 h+='<div style="display:flex;gap:8px;margin-top:16px"><button class="btn btn-approve" id="cf-save" style="flex:1" onclick="catSubmit()">Salvar na loja</button><button class="btn" style="background:var(--surface2);color:var(--muted);border:1px solid var(--border)" onclick="catList()">Cancelar</button></div></div>';
 document.getElementById('cat-body').innerHTML=h;
 if(i<0){var nm=document.getElementById('cf-name');nm.addEventListener('input',function(){var pa=document.getElementById('cf-pasta');if(!pa.dataset.touched)pa.value=nm.value;});
  document.getElementById('cf-pasta').addEventListener('input',function(){this.dataset.touched='1';});}}
function catPickApk(){var f=document.getElementById('cf-apk').files[0];var info=document.getElementById('cf-apk-info');if(!f){info.textContent='';return;}
 info.textContent='Lendo o pacote…';apkInfo(f).then(function(m){
  if(!m||!m.pkg){info.textContent='Não consegui ler o pacote deste arquivo — digite o pacote manualmente.';return;}
  var pk=document.getElementById('cf-pkg');
  if(catEditIdx>=0&&pk.value&&pk.value!==m.pkg){info.innerHTML='<span style="color:var(--red)">Atenção: este arquivo é do pacote <b>'+esc(m.pkg)+'</b>, mas o app é <b>'+esc(pk.value)+'</b>.</span>';return;}
  pk.value=m.pkg;var nm=document.getElementById('cf-name');if(!nm.value&&m.label&&m.label.charAt(0)!=='@'){nm.value=m.label;nm.dispatchEvent(new Event('input'));}
  info.textContent='Pacote '+m.pkg+(m.ver?(' · versão '+m.ver):'')+' · '+fmtSize(f.size);
  var ii=document.getElementById('cf-icon-info'),pv=document.getElementById('cf-icon-prev'),none=document.getElementById('cf-icon-none');
  function showIcon(fileObj,txt){catAutoIcon=fileObj;pv.src=URL.createObjectURL(fileObj);pv.style.display='';if(none)none.style.display='none';ii.textContent=txt;}
  if(m.icon&&m.icon.svg){svgToPng(m.icon.svg).then(function(b){showIcon(new File([b],'icon.png',{type:'image/png'}),'Ícone desenhado a partir do APK (ícone vetorial). Confira se ficou certo; se não, use "usar outro ícone".');})
   .catch(function(){catAutoIcon=null;ii.textContent='Não consegui desenhar o ícone deste APK — use "usar outro ícone".';document.getElementById('cf-icon').style.display='block';document.getElementById('cf-icon-link').style.display='none';});}
  else if(m.icon&&m.icon.bytes){var mime=m.icon.ext==='webp'?'image/webp':(m.icon.ext==='jpg'?'image/jpeg':'image/png');showIcon(new File([m.icon.bytes],'icon.'+(m.icon.ext||'png'),{type:mime}),'Ícone tirado do APK. Será salvo junto.');}
  else{catAutoIcon=null;ii.textContent='Não achei o ícone dentro deste APK — use "usar outro ícone".';document.getElementById('cf-icon').style.display='block';document.getElementById('cf-icon-link').style.display='none';}
 }).catch(function(){info.textContent='Não consegui ler o pacote — digite manualmente.';});}
function catSubmit(){if(catSaving)return;
 var orig=catEditIdx>=0?CAT.apps[catEditIdx]:null;
 var name=document.getElementById('cf-name').value.trim();var pkg=document.getElementById('cf-pkg').value.trim();
 var apk=document.getElementById('cf-apk').files[0];var icon=document.getElementById('cf-icon').files[0]||catAutoIcon;
 var exFiles=Array.prototype.slice.call(document.getElementById('cf-extras').files||[]);var pasta=document.getElementById('cf-pasta').value.trim().replace(/^\\/+|\\/+$/g,'');
 var grupos=Array.prototype.slice.call(document.querySelectorAll('.cf-g')).filter(function(c){return c.checked;}).map(function(c){return c.value;});
 if(!name){toast('Digite o nome do app');return;}
 if(!pkg||!/^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$/.test(pkg)){toast('Pacote inválido (ex.: com.empresa.app)');return;}
 if(!orig&&!apk){toast('Escolha o APK do app');return;}
 if(!grupos.length){toast('Marque pelo menos um grupo');return;}
 var dest=document.getElementById('cf-dest').value;
 if(exFiles.length&&!pasta){toast('Digite a pasta dos extras dentro de Download');return;}
 if((dest==='data'||dest==='download_zip'||dest==='raiz')&&exFiles.some(function(f){return !/\\.zip$/i.test(f.name);})){toast('Para Data/extrair, envie a pasta do jogo compactada em .zip');return;}
 if(!orig&&CAT.apps.some(function(a){return a.package===pkg;})){toast('Esse pacote já está na loja — use Editar');return;}
 var entry=JSON.parse(JSON.stringify(orig||{}));
 entry.name=name;entry.package=pkg;entry.desc=document.getElementById('cf-desc').value.trim();entry.plano=document.getElementById('cf-plano').value;entry.grupos=grupos;
 var tut=document.getElementById('cf-tut').value.replace(/\\r/g,'').trim();if(tut)entry.tutorial=tut;else delete entry.tutorial;
 var dels=Array.prototype.slice.call(document.querySelectorAll('.cf-exdel')).filter(function(c){return c.checked;}).map(function(c){return +c.value;});
 var extras=(entry.extras||[]).filter(function(x,k){return dels.indexOf(k)<0;});
 var jobs=[];
 if(apk)jobs.push({file:apk,key:'apps/'+apk.name,set:function(u){entry.url=u;entry.build=(orig?(parseInt(orig.build)||0)+1:1);}});
 var apk9=(document.getElementById('cf-apk9')||{}).files;apk9=apk9&&apk9[0];
 if(document.getElementById('cf-a9del')&&document.getElementById('cf-a9del').checked&&!apk9){delete entry.url_a9;delete entry.build_a9;}
 if(apk9)jobs.push({file:apk9,key:'apps/a9_'+apk9.name,set:function(u){entry.url_a9=u;entry.build_a9=(parseInt(entry.build_a9)||0)+1;}});
 if(icon){var ext=(icon.name.split('.').pop()||'png').toLowerCase();jobs.push({file:icon,key:'icons/'+pkg+'.'+ext,set:function(u){entry.icon=u+'?v='+Date.now();}});}
 exFiles.forEach(function(f){jobs.push({file:f,key:'extras/'+pkg+'/'+f.name,set:function(u){extras=extras.filter(function(x){return !(x.nome===f.name&&(x.destino||'download')===dest);});var it={url:u,pasta:pasta,nome:f.name};if(dest!=='download')it.destino=dest;extras.push(it);}});});
 catSaving=true;document.getElementById('cf-save').disabled=true;upTarget='cat';upBar(0);
 var k=0;function nextJob(){if(k>=jobs.length)return Promise.resolve();var j=jobs[k++];
  return uploadOne(j.file,j.key,k,jobs.length).then(function(){j.set(keyUrl(j.key));return nextJob();});}
 nextJob().then(function(){
   if(extras.length)entry.extras=extras;else delete entry.extras;
   if(!entry.build)entry.build=1;
   if(orig)CAT.apps[catEditIdx]=entry;else CAT.apps.push(entry);
   catMsg('Salvando o catálogo…');return catSave();})
 .then(function(){toast('✓ '+name+' salvo na loja');catMsg('✓ Salvo. Os carros já veem a mudança ao atualizar a loja.');catList();})
 .catch(function(e){catMsg('✕ '+(e&&e.message?e.message:e));if(orig)CAT.apps[catEditIdx]=orig;})
 .then(function(){catSaving=false;upTarget='up';var b=document.getElementById('cf-save');if(b)b.disabled=false;upBar(null);upTarget='cat';upBar(null);upTarget='up';});}
/* leitura do APK/XAPK direto no navegador (sem enviar nada): pacote, nome, versão e ícone */
function u16(dv,o){return dv.getUint16(o,true);}function u32(dv,o){return dv.getUint32(o,true);}
function u64(dv,o){return dv.getUint32(o,true)+dv.getUint32(o+4,true)*4294967296;}
function zipIndex(file){var tailLen=Math.min(file.size,65557);
 return file.slice(file.size-tailLen).arrayBuffer().then(function(tb){var dv=new DataView(tb);var e=-1;
  for(var i=tb.byteLength-22;i>=0;i--){if(u32(dv,i)===0x06054b50){e=i;break;}}if(e<0)throw new Error('zip');
  var cdSize=u32(dv,e+12),cdOff=u32(dv,e+16);
  if(cdOff===0xffffffff||cdSize===0xffffffff){var loc=e-20;if(loc<0||u32(dv,loc)!==0x07064b50)throw new Error('zip64');var z64=u64(dv,loc+8);
   return file.slice(z64,z64+56).arrayBuffer().then(function(b){var d=new DataView(b);return [u64(d,40),u64(d,48)];});}
  return [cdSize,cdOff];}).then(function(cd){return file.slice(cd[1],cd[1]+cd[0]).arrayBuffer();}).then(function(cb){var dv=new DataView(cb);var o=0;var dec=new TextDecoder();var idx={};
  while(o+46<=cb.byteLength&&u32(dv,o)===0x02014b50){var method=u16(dv,o+10),comp=u32(dv,o+20),unc=u32(dv,o+24),nl=u16(dv,o+28),el=u16(dv,o+30),cl=u16(dv,o+32),lo=u32(dv,o+42);
   var name=dec.decode(new Uint8Array(cb,o+46,nl));var x=o+46+nl,xe=x+el;
   while(x+4<=xe){var id=u16(dv,x),sz=u16(dv,x+2),q=x+4;if(id===1){if(unc===0xffffffff){unc=u64(dv,q);q+=8;}if(comp===0xffffffff){comp=u64(dv,q);q+=8;}if(lo===0xffffffff){lo=u64(dv,q);}}x+=4+sz;}
   idx[name]={method:method,comp:comp,lo:lo};o+=46+nl+el+cl;}
  return idx;});}
function zipRead(file,en){if(!en)return Promise.resolve(null);
 return file.slice(en.lo,en.lo+30).arrayBuffer().then(function(lb){var d=new DataView(lb);var start=en.lo+30+u16(d,26)+u16(d,28);var blob=file.slice(start,start+en.comp);
  if(en.method===0)return blob.arrayBuffer();
  if(en.method===8&&typeof DecompressionStream!=='undefined')return new Response(blob.stream().pipeThrough(new DecompressionStream('deflate-raw'))).arrayBuffer();
  return null;});}
function strPool(dv,buf,o){var hs=u16(dv,o+2),cnt=u32(dv,o+8),flags=u32(dv,o+16),sStart=u32(dv,o+20);var utf8=(flags&0x100)!==0;var out=[];var dec=new TextDecoder();
 for(var i=0;i<cnt;i++){var so=o+sStart+u32(dv,o+hs+i*4);try{
  if(utf8){var a=dv.getUint8(so);so+=(a&0x80)?2:1;var bl=dv.getUint8(so);if(bl&0x80){bl=((bl&0x7f)<<8)|dv.getUint8(so+1);so+=2;}else so+=1;out.push(dec.decode(new Uint8Array(buf,so,bl)));}
  else{var l=u16(dv,so);so+=2;if(l&0x8000){l=((l&0x7fff)<<16)|u16(dv,so);so+=2;}var t='';for(var c=0;c<l;c++)t+=String.fromCharCode(u16(dv,so+c*2));out.push(t);}
 }catch(e){out.push('');}}return out;}
/* XML binário do Android -> lista de elementos {name, attrs:{nome:{raw,type,data}}} */
function axmlParse(buf){var dv=new DataView(buf);if(buf.byteLength<8||u16(dv,0)!==3)return null;var o=u16(dv,2);var strs=[];var end=Math.min(u32(dv,4),buf.byteLength);var els=[];
 function str(i){return (i>=0&&i<strs.length)?strs[i]:null;}
 while(o+8<=end){var type=u16(dv,o),hs=u16(dv,o+2),size=u32(dv,o+4);if(!size)break;
  if(type===1)strs=strPool(dv,buf,o);
  else if(type===0x0102){var ext=o+hs;var el={name:str(u32(dv,ext+4)),attrs:{}};var as=u16(dv,ext+8),az=u16(dv,ext+10),ac=u16(dv,ext+12);
   for(var k=0;k<ac;k++){var ao=ext+as+k*az;var an=str(u32(dv,ao+4)),raw=u32(dv,ao+8);el.attrs[an]={raw:raw!==0xffffffff?str(raw):null,type:dv.getUint8(ao+15),data:u32(dv,ao+16)};}
   els.push(el);}
  else if(type===0x0103){els.push({end:true,name:str(u32(dv,o+hs+4))});}
  o+=size;}return els;}
function axmlInfo(buf){var els=axmlParse(buf);if(!els)return null;var res={};
 els.forEach(function(el){if(el.end)return;var A=el.attrs;
  if(el.name==='manifest'){if(A.package)res.pkg=A.package.raw;if(A.versionName)res.ver=A.versionName.raw||'';if(A.versionCode&&A.versionCode.type>=16)res.code=A.versionCode.data;}
  if(el.name==='application'){if(A.icon&&A.icon.type===1)res.icon=A.icon.data;if(A.roundIcon&&A.roundIcon.type===1)res.roundIcon=A.roundIcon.data;
   if(A.label){if(A.label.type===3)res.label=A.label.raw;else if(A.label.type===1)res.labelRef=A.label.data;}}});
 return res.pkg?res:null;}
/* resources.arsc -> {id: [{density, type, value}]} (só o que precisamos: textos e caminhos de arquivo) */
function arscParse(buf){var dv=new DataView(buf);if(u16(dv,0)!==2)return null;var o=u16(dv,2);var gstr=[];var map={};
 while(o+8<=buf.byteLength){var type=u16(dv,o),hs=u16(dv,o+2),size=u32(dv,o+4);if(!size)break;
  if(type===1)gstr=strPool(dv,buf,o);
  else if(type===0x0200){var pid=u32(dv,o+8);var po=o+hs,pend=o+size;
   while(po+8<=pend){var t=u16(dv,po),th=u16(dv,po+2),ts=u32(dv,po+4);if(!ts)break;
    if(t===0x0201){var tid=dv.getUint8(po+8),flags=dv.getUint8(po+9),cnt=u32(dv,po+12),est=u32(dv,po+16);var dens=u16(dv,po+20+14);
     for(var i=0;i<cnt;i++){var eoff,eidx=i;
      if(flags&1){if(i*4+4>th+cnt*4)break;eidx=u16(dv,po+th+i*4);eoff=u16(dv,po+th+i*4+2)*4;}else{eoff=u32(dv,po+th+i*4);if(eoff===0xffffffff)continue;}
      var eo=po+est+eoff;if(eo+16>po+ts)continue;var ef=u16(dv,eo+2);if(ef&1)continue;
      var vt=dv.getUint8(eo+8+3),vd=u32(dv,eo+8+4);var rid=((pid&0xff)<<24)|(tid<<16)|eidx;rid=rid>>>0;
      (map[rid]=map[rid]||[]).push({density:dens,type:vt,value:vt===3?gstr[vd]:vd});}}
    po+=ts;}}
  o+=size;}return map;}
function bestFile(map,rid,depth){var list=(map&&map[rid])||[];depth=depth||0;
 var files=list.filter(function(v){return v.type===3&&v.value;});
 var imgs=files.filter(function(v){return /\\.(png|webp|jpg)$/i.test(v.value);});
 function dv(d){return d===0xfffe||d===0xffff?0:d;}
 if(imgs.length){imgs.sort(function(a,b){return dv(b.density)-dv(a.density);});return {path:imgs[0].value};}
 var refs=list.filter(function(v){return v.type===1;});if(refs.length&&depth<3)return bestFile(map,refs[0].value,depth+1);
 var xml=files.filter(function(v){return /\\.xml$/i.test(v.value);});if(xml.length)return {xml:xml[0].value};
 return null;}
/* ---- ícones vetoriais (XML) -> SVG ---- */
function flt(at,def){if(!at)return def;if(at.type===4){var b=new DataView(new ArrayBuffer(4));b.setUint32(0,at.data);return b.getFloat32(0);}
 if(at.type===16||at.type===17)return at.data|0;if(at.type===5||at.type===6){return (at.data>>>8)*Math.pow(2,-[0,7,15,23][(at.data>>4)&3]);}if(at.raw!=null){var v=parseFloat(at.raw);return isNaN(v)?def:v;}return def;}
function colorOf(at,map){if(!at)return null;var t=at.type,d=at.data;
 if(t===1||t===2){var l=(map[d]||[]).filter(function(x){return x.type>=0x1c&&x.type<=0x1f;});if(!l.length)return null;d=l[0].value;t=l[0].type;}
 if(t>=0x1c&&t<=0x1f){var a=(t===0x1d||t===0x1f)?255:((d>>>24)&255);return 'rgba('+((d>>>16)&255)+','+((d>>>8)&255)+','+(d&255)+','+(a/255).toFixed(3)+')';}
 if(at.raw&&at.raw.charAt(0)==='#'){return at.raw;}return null;}
function escA(v){return String(v).replace(/&/g,'&amp;').replace(/"/g,'&quot;').replace(/</g,'&lt;');}
function vectorSvg(els,map){var root=null,out='',depth=0;
 els.forEach(function(el){if(el.end){if(el.name==='group')out+='</g>';return;}var A=el.attrs;
  if(el.name==='vector'){root={w:flt(A.viewportWidth,24),h:flt(A.viewportHeight,24)};}
  else if(el.name==='group'){var px=flt(A.pivotX,0),py=flt(A.pivotY,0);
   out+='<g transform="translate('+flt(A.translateX,0)+' '+flt(A.translateY,0)+') translate('+px+' '+py+') rotate('+flt(A.rotation,0)+') scale('+flt(A.scaleX,1)+' '+flt(A.scaleY,1)+') translate('+(-px)+' '+(-py)+')">';}
  else if(el.name==='path'&&A.pathData&&A.pathData.raw){var f=colorOf(A.fillColor,map),st=colorOf(A.strokeColor,map);
   out+='<path d="'+escA(A.pathData.raw)+'" fill="'+(f||'none')+'"'+(A.fillAlpha?' fill-opacity="'+flt(A.fillAlpha,1)+'"':'')+(A.fillType&&A.fillType.data===1?' fill-rule="evenodd"':'')
    +(st?' stroke="'+st+'" stroke-width="'+flt(A.strokeWidth,1)+'"'+(A.strokeAlpha?' stroke-opacity="'+flt(A.strokeAlpha,1)+'"':''):'')+'/>';}});
 return root?{w:root.w,h:root.h,body:out}:null;}
/* devolve {w,h,body} desenhando um drawable XML (vector, adaptive-icon, inset) ou PNG */
function drawableSvg(file,idx,map,rid,depth){depth=depth||0;if(depth>4)return Promise.resolve(null);
 var col=colorOf({type:1,data:rid},map);if(col)return Promise.resolve({w:108,h:108,body:'<rect width="108" height="108" fill="'+col+'"/>'});
 var f=bestFile(map,rid);if(!f)return Promise.resolve(null);
 if(f.path)return zipRead(file,idx[f.path]).then(function(b){if(!b)return null;var bin='';var u=new Uint8Array(b);for(var i=0;i<u.length;i+=8192)bin+=String.fromCharCode.apply(null,u.subarray(i,i+8192));
  var mime=/\.webp$/i.test(f.path)?'image/webp':'image/png';return {w:108,h:108,body:'<image href="data:'+mime+';base64,'+btoa(bin)+'" width="108" height="108"/>',png:b,ext:f.path.split('.').pop().toLowerCase()};});
 return zipRead(file,idx[f.xml]).then(function(b){var els=b?axmlParse(b):null;if(!els||!els.length)return null;var first=els[0],A=first.attrs;
  if(first.name==='vector')return vectorSvg(els,map);
  if(first.name==='bitmap'&&A.src&&A.src.type===1)return drawableSvg(file,idx,map,A.src.data,depth+1);
  if(first.name==='inset'){
   var insA=A.insetLeft||A.inset;var ins=flt(insA,0);var k=insA&&insA.type===5?ins/108:ins;if(!(k>0&&k<0.5))k=0;
   var child=(A.drawable&&A.drawable.type===1)?drawableSvg(file,idx,map,A.drawable.data,depth+1)
     :Promise.resolve(els.length>1&&els[1].name==='vector'?vectorSvg(els.slice(1),map):null);
   return child.then(function(d){if(!d)return null;
    return {w:d.w,h:d.h,body:'<g transform="translate('+(d.w*k)+' '+(d.h*k)+') scale('+(1-2*k)+')">'+d.body+'</g>'};});}
  if(first.name==='adaptive-icon'){var bg=null,fg=null;els.forEach(function(e){if(e.end)return;if(e.name==='background'&&e.attrs.drawable)bg=e.attrs.drawable;if(e.name==='foreground'&&e.attrs.drawable)fg=e.attrs.drawable;});
   function layer(at){if(!at)return Promise.resolve(null);if(at.type>=0x1c&&at.type<=0x1f)return Promise.resolve({w:108,h:108,body:'<rect width="108" height="108" fill="'+colorOf(at,map)+'"/>'});
    if(at.type===1){if((at.data>>>24)===1){var sys={0x0106000b:'#ffffff',0x0106000c:'#000000',0x0106000d:'rgba(0,0,0,0)'}[at.data]||'#2b2f36';
      return Promise.resolve({w:108,h:108,body:'<rect width="108" height="108" fill="'+sys+'"/>'});}   // cor do sistema Android
     return drawableSvg(file,idx,map,at.data,depth+1);}
    return Promise.resolve(null);}
   return Promise.all([layer(bg),layer(fg)]).then(function(ls){var body='';ls.forEach(function(l){if(l)body+='<svg width="108" height="108" viewBox="0 0 '+l.w+' '+l.h+'" preserveAspectRatio="none">'+l.body+'</svg>';});
    return body?{w:108,h:108,body:body,adaptive:true}:null;});}
  return null;});}
function svgDoc(d){var vb=d.adaptive?'18 18 72 72':('0 0 '+d.w+' '+d.h);
 return '<svg xmlns="http://www.w3.org/2000/svg" width="192" height="192" viewBox="'+vb+'">'+d.body+'</svg>';}
/* no navegador: SVG -> PNG 192x192 */
function svgToPng(svg){return new Promise(function(ok,fail){var img=new Image();var url=URL.createObjectURL(new Blob([svg],{type:'image/svg+xml'}));
 img.onload=function(){try{var c=document.createElement('canvas');c.width=192;c.height=192;var g=c.getContext('2d');g.drawImage(img,0,0,192,192);URL.revokeObjectURL(url);c.toBlob(function(b){b?ok(b):fail(new Error('png'));},'image/png');}catch(e){fail(e);}};
 img.onerror=function(){URL.revokeObjectURL(url);fail(new Error('svg'));};img.src=url;});}
function apkIcon(file,idx,map,ids){var tried=0;
 function tryId(k){if(k>=ids.length)return Promise.resolve(null);var rid=ids[k];if(!rid)return tryId(k+1);var f=bestFile(map,rid);if(!f)return tryId(k+1);
  if(f.path)return zipRead(file,idx[f.path]).then(function(b){return b?{bytes:b,ext:f.path.split('.').pop().toLowerCase()}:tryId(k+1);});
  // ícone em XML (vetor / adaptativo): desenha como SVG
  return drawableSvg(file,idx,map,rid,0).catch(function(){return null;}).then(function(d){if(!d)return tryId(k+1);if(d.png&&!d.adaptive)return {bytes:d.png,ext:d.ext};return {svg:svgDoc(d)};});}
 return tryId(0).then(function(r){if(r)return r;
  // plano B: maior ic_launcher*.png dentro de res/
  var best=null;Object.keys(idx).forEach(function(n){if(/^res\\/(mipmap|drawable)[^/]*\\/ic_launcher[^/]*\\.(png|webp)$/i.test(n)&&!/foreground|background|monochrome/i.test(n)){var sc=/xxxhdpi/.test(n)?4:/xxhdpi/.test(n)?3:/xhdpi/.test(n)?2:1;if(!best||sc>best.sc)best={n:n,sc:sc};}});
  if(!best)return null;return zipRead(file,idx[best.n]).then(function(b){return b?{bytes:b,ext:best.n.split('.').pop().toLowerCase()}:null;});});}
function apkInfo(file){var low=file.name.toLowerCase();
 return zipIndex(file).then(function(idx){
  if(low.endsWith('.xapk')||low.endsWith('.apks')){
   var mf=idx['manifest.json']?'manifest.json':(idx['info.json']?'info.json':null);
   return zipRead(file,idx[mf]).then(function(b){var j=b?JSON.parse(new TextDecoder().decode(b)):{};
    var info={pkg:j.package_name||j.pname||j.packageName,label:j.name||j.label||'',ver:j.version_name||j.versionName||''};
    var iconName=idx['icon.png']?'icon.png':(idx['icon.webp']?'icon.webp':null);
    if(iconName)return zipRead(file,idx[iconName]).then(function(ib){if(ib)info.icon={bytes:ib,ext:iconName.split('.').pop()};return info;});
    // sem icon.png: tenta o APK base de dentro do pacote
    var base=info.pkg&&idx[info.pkg+'.apk']?info.pkg+'.apk':(idx['base.apk']?'base.apk':null);
    if(!base)return info;
    return zipRead(file,idx[base]).then(function(ab){if(!ab)return info;return apkInfo(new File([ab],'base.apk')).then(function(r){if(r&&r.icon)info.icon=r.icon;if(!info.label&&r&&r.label)info.label=r.label;return info;});});});}
  return zipRead(file,idx['AndroidManifest.xml']).then(function(mb){var m=mb?axmlInfo(mb):null;if(!m)return null;
   return zipRead(file,idx['resources.arsc']).then(function(rb){var map=null;try{map=rb?arscParse(rb):null;}catch(e){map=null;}
    if(map&&!m.label&&m.labelRef){var lv=(map[m.labelRef]||[]).filter(function(v){return v.type===3&&v.value;});if(lv.length)m.label=lv[0].value;}
    return apkIcon(file,idx,map||{},[m.icon,m.roundIcon]).catch(function(){return null;}).then(function(ic){if(ic)m.icon=ic;else delete m.icon;return m;});});});});}
var tTimer;function toast(m){var t=document.getElementById('toast');t.textContent=m;t.classList.add('show');clearTimeout(tTimer);tTimer=setTimeout(function(){t.classList.remove('show');},2600);}
function setWho(){var av=document.getElementById('whoav');av.textContent=(currentUser||'?').charAt(0);av.style.background=userColor(currentUser);document.getElementById('whoami').textContent=currentUser||'';}
function doLogin(e){e.preventDefault();var u=(document.getElementById('lu').value||'').trim();var p=document.getElementById('lp').value||'';var err=document.getElementById('login-err');err.textContent='';
 fetch('/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({user:u,pass:p})}).then(function(r){return r.json().then(function(j){return {ok:r.ok,j:j};});}).then(function(res){
  if(!res.ok||res.j.error){err.textContent='Usuário ou senha inválidos.';return;}
  TOKEN=res.j.token;currentUser=res.j.user;try{localStorage.setItem('ubyd_token',TOKEN);localStorage.setItem('ubyd_user',currentUser);}catch(e){}
  setWho();document.getElementById('login').style.display='none';document.getElementById('lp').value='';loadCars();
 }).catch(function(){err.textContent='Falha de conexão.';});}
function doLogout(){TOKEN=null;currentUser=null;try{localStorage.removeItem('ubyd_token');localStorage.removeItem('ubyd_user');localStorage.removeItem(CARS_CACHE);}catch(e){}cars=[];
 document.getElementById('lu').value='';document.getElementById('lp').value='';document.getElementById('login-err').textContent='';document.getElementById('login').style.display='flex';}
function logout(){doLogout();}
function showForgot(){document.getElementById('form-login').style.display='none';document.getElementById('form-forgot').style.display='';document.getElementById('fg-a').style.display='';document.getElementById('fg-b').style.display='none';document.getElementById('fg-btn').textContent='Enviar código';document.getElementById('fg-err').textContent='';document.getElementById('fu').value='';document.getElementById('fc').value='';document.getElementById('fp').value='';window._fgPhase='a';}
function backToLogin(){document.getElementById('form-forgot').style.display='none';document.getElementById('form-login').style.display='';}
function forgotSubmit(e){e.preventDefault();var err=document.getElementById('fg-err');err.style.color='';err.textContent='';var btn=document.getElementById('fg-btn');
 if(window._fgPhase!=='b'){var u=(document.getElementById('fu').value||'').trim();if(!u){err.textContent='Digite o usuário.';return false;}
  btn.textContent='Enviando…';
  fetch('/api/forgot-request',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({user:u})}).then(function(r){return r.json().then(function(j){return{ok:r.ok,j:j};});}).then(function(res){
   if(!res.ok){err.textContent=(res.j&&res.j.error)||'Falha. Tente de novo.';btn.textContent='Enviar código';return;}
   window._fgUser=u;window._fgPhase='b';document.getElementById('fg-a').style.display='none';document.getElementById('fg-b').style.display='';
   document.getElementById('fg-hint').textContent='Enviamos um código para '+((res.j&&res.j.hint)||'o e-mail cadastrado')+'. Ele vale 24 h e só pode ser usado uma vez.';
   btn.textContent='Salvar nova senha';
  }).catch(function(){err.textContent='Falha de conexão.';btn.textContent='Enviar código';});
  return false;}
 var code=(document.getElementById('fc').value||'').replace(/\\D/g,'');var pass=document.getElementById('fp').value||'';
 if(code.length<4){err.textContent='Digite o código recebido.';return false;}
 if(pass.length<8){err.textContent='A nova senha precisa ter pelo menos 8 caracteres.';return false;}
 btn.textContent='Salvando…';
 fetch('/api/forgot-verify',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({user:window._fgUser,code:code})}).then(function(r){return r.json().then(function(j){return{ok:r.ok,j:j};});}).then(function(res){
  if(!res.ok){err.textContent=(res.j&&res.j.error)||'Código inválido.';btn.textContent='Salvar nova senha';return;}
  fetch('/api/forgot-set',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({rt:res.j.rt,pass:pass})}).then(function(r){return r.json().then(function(j){return{ok:r.ok,j:j};});}).then(function(res2){
   if(!res2.ok){err.textContent=(res2.j&&res2.j.error)||'Não consegui salvar.';btn.textContent='Salvar nova senha';return;}
   backToLogin();var le=document.getElementById('login-err');le.style.color='#2bd67b';le.textContent='Senha alterada! Entre com a nova senha.';document.getElementById('lu').value=window._fgUser;
  }).catch(function(){err.textContent='Falha de conexão.';btn.textContent='Salvar nova senha';});
 }).catch(function(){err.textContent='Falha de conexão.';btn.textContent='Salvar nova senha';});
 return false;}
function trocarSenha(){var cur=prompt('Senha atual:');if(cur==null)return;var nw=prompt('Nova senha (mín. 8 caracteres):');if(nw==null)return;if((nw||'').length<8){toast('A nova senha precisa ter 8+ caracteres.');return;}
 api('/api/change-pass',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({cur:cur,new:nw})}).then(function(r){return r.json().then(function(j){return{ok:r.ok,j:j};});}).then(function(res){toast(res.ok?'Senha alterada ✓':((res.j&&res.j.error)||'Falha'));}).catch(function(){toast('Falha de conexão.');});}
if(TOKEN){setWho();document.getElementById('login').style.display='none';loadCars();}
render();
</script><script>${TELE_UI_JS}</script></body></html>`;
