// Página /chery — instalador WebUSB para Chery/Jaecoo/Omoda (DesaySV).
// Conecta no ADB do carro pelo cabo (WebUSB), instala o Upgrade Lab, define como Device Owner,
// concede todas as permissões possíveis ao app (e o app, já como DO, libera os apps da loja).
// Servida pelo worker em GET /chery (atrás do login da equipe: usa o token do painel no localStorage).
// Lib de ADB: ya-webadb (@yume-chan/adb) via esm.sh. Cálculo/fluxo 100% no navegador.
//
// IMPORTANTE: o JS interno não usa crase nem ${...} (fica dentro deste template literal).

export const CHERY_HTML = `<!doctype html><html lang="pt-br"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Instalar no Chery — Upgrade Lab</title>
<style>
:root{--bg:#0f1113;--card:#15181b;--line:#23282c;--tx:#e7ebee;--mut:#8a9299;--teal:#1fb98a;--red:#ff6b6b}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--tx);font-family:-apple-system,Segoe UI,Roboto,sans-serif;-webkit-font-smoothing:antialiased}
.wrap{max-width:480px;margin:0 auto;padding:22px 16px 40px}
h1{font-size:20px;margin:0 0 4px}
.sub{color:var(--mut);font-size:13px;line-height:1.5;margin:0 0 18px}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:15px 15px 17px;margin-bottom:14px}
.card h2{font-size:12px;letter-spacing:.7px;text-transform:uppercase;color:var(--mut);margin:0 0 10px;font-weight:700}
.row{display:flex;align-items:flex-start;gap:10px;margin:10px 0;font-size:13.5px;line-height:1.45}
.row .ic{width:20px;height:20px;flex:0 0 20px;border-radius:50%;border:1px solid var(--line);display:flex;align-items:center;justify-content:center;font-size:12px;color:var(--mut);margin-top:1px}
.row.ok .ic{border-color:var(--teal);background:rgba(31,185,138,.15);color:var(--teal)}
.row.run .ic{border-color:var(--teal);color:var(--teal)}
.row.err .ic{border-color:var(--red);color:var(--red)}
.row.ok span{color:var(--tx)} .row.run span{color:var(--tx)} .row small{display:block;color:var(--mut);font-size:11.5px;margin-top:2px;word-break:break-word}
.btn{width:100%;height:48px;border:none;border-radius:11px;background:var(--teal);color:#06281c;font-size:15px;font-weight:700;cursor:pointer}
.btn:disabled{opacity:.5;cursor:default}
.btn.ghost{background:transparent;border:1px solid var(--line);color:var(--mut);height:42px;font-size:13px;font-weight:600;margin-top:10px}
.seg{display:flex;gap:8px;margin:0 0 4px}
.seg button{flex:1;height:38px;border-radius:9px;border:1px solid var(--line);background:transparent;color:var(--mut);font-size:13px;cursor:pointer}
.seg button.on{border-color:var(--teal);background:rgba(31,185,138,.14);color:var(--teal);font-weight:700}
.li{display:flex;gap:9px;margin:9px 0;font-size:13px;color:var(--mut);line-height:1.45}.li b{color:var(--tx)}
.lk{color:var(--teal);text-decoration:none;font-weight:600}
.err-box{background:rgba(255,107,107,.1);border:1px solid rgba(255,107,107,.4);border-radius:10px;padding:11px 12px;font-size:12.5px;color:#ffc2c2;margin-top:12px;white-space:pre-wrap;word-break:break-word}
.ok-box{text-align:center;padding:10px 0}
.ok-box .big{width:66px;height:66px;border-radius:50%;background:rgba(31,185,138,.15);display:inline-flex;align-items:center;justify-content:center;margin-bottom:10px}
.ok-box .big svg{width:34px;height:34px;stroke:var(--teal)}
.log{margin-top:6px;max-height:160px;overflow:auto;font-family:ui-monospace,Menlo,monospace;font-size:11px;color:var(--mut);background:#0b0d0e;border:1px solid var(--line);border-radius:9px;padding:9px}
.hide{display:none}
</style></head>
<body><div class="wrap">
<h1>Instalar no Chery</h1>
<p class="sub">Conecta a central pelo cabo USB, instala o Upgrade Lab e deixa o carro pronto (Device Owner + permissões), igual a um BYD simples.</p>

<div id="gate" class="card hide">
  <h2>Acesso</h2>
  <p class="li">Entre primeiro no <a class="lk" href="/">painel da equipe</a> neste navegador. Depois volte para esta página.</p>
</div>

<div id="main" class="hide">
  <div class="card">
    <h2>Antes de conectar</h2>
    <div class="li"><span>1.</span><span>Use <b>Chrome</b> ou <b>Edge</b> (celular Android ou notebook). Não funciona em iPhone/iPad.</span></div>
    <div class="li"><span>2.</span><span>Cabo <b>USB-A ↔ USB-A</b> na porta do <b>CarPlay/Android Auto</b> do carro (não a de carga).</span></div>
    <div class="li"><span>3.</span><span><b>Depuração ADB</b> ligada no menu de engenharia. Calcule a senha no painel (botão <b>Senha Chery</b>).</span></div>
  </div>

  <div class="card">
    <h2>Versão do app a instalar</h2>
    <div class="seg"><button id="src-teste" class="on" type="button">Canal de teste</button><button id="src-prod" type="button">Produção</button></div>
    <p class="li" id="src-note" style="margin-top:6px">Teste = última build (inclui suporte Chery). Produção = versão da frota.</p>
  </div>

  <div id="steps" class="card hide"><h2>Instalação</h2><div id="steplist"></div><pre id="log" class="log hide"></pre></div>

  <div id="done" class="card hide"><div class="ok-box">
    <div class="big"><svg viewBox="0 0 24 24" fill="none" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><path d="M20 6 9 17l-5-5"/></svg></div>
    <div style="font-size:18px;font-weight:700">Pronto!</div>
    <div style="color:var(--mut);font-size:13px;margin-top:4px">O carro já aparece no painel. Daqui pra frente, tudo remoto.</div>
  </div></div>

  <div id="errbox" class="err-box hide"></div>

  <button id="go" class="btn">Conectar central e instalar</button>
  <button id="again" class="btn ghost hide">Instalar em outro carro</button>
</div>

<script type="module">
var $=function(id){return document.getElementById(id);};
var APK_TESTE='/f/'+encodeURIComponent('app')+'/'+encodeURIComponent('Unlock_BYD-teste.apk');
var APK_PROD='/f/'+encodeURIComponent('app')+'/'+encodeURIComponent('Unlock_BYD.apk');
var PKG='com.euler.catalog';
var ADMIN=PKG+'/.CatalogAdminReceiver';
var apkUrl=APK_TESTE;

// gate pelo login da equipe
(function(){var t=null;try{t=localStorage.getItem('ubyd_token');}catch(e){}
 if(t){$('main').classList.remove('hide');}else{$('gate').classList.remove('hide');}})();

$('src-teste').onclick=function(){apkUrl=APK_TESTE;$('src-teste').classList.add('on');$('src-prod').classList.remove('on');};
$('src-prod').onclick=function(){apkUrl=APK_PROD;$('src-prod').classList.add('on');$('src-teste').classList.remove('on');};

// passos exibidos
var STEPS=[
 ['conn','Conectar ao carro (ADB)'],
 ['dl','Baixar o Upgrade Lab'],
 ['push','Transferir para o carro'],
 ['inst','Instalar o app'],
 ['do','Definir como Device Owner'],
 ['perm','Conceder permissões (localização, armazenamento, instalação…)'],
 ['start','Iniciar o app']
];
function drawSteps(){var h='';for(var i=0;i<STEPS.length;i++){h+='<div class="row" id="st-'+STEPS[i][0]+'"><div class="ic">'+(i+1)+'</div><span>'+STEPS[i][1]+'<small></small></span></div>';}$('steplist').innerHTML=h;}
function setStep(k,state,detail){var el=$('st-'+k);if(!el)return;el.className='row '+(state||'');var ic=el.querySelector('.ic');if(state==='ok')ic.innerHTML='&#10003;';else if(state==='run')ic.innerHTML='…';else if(state==='err')ic.innerHTML='&#10005;';if(detail!=null)el.querySelector('small').textContent=detail;}
function logln(s){var l=$('log');l.classList.remove('hide');l.textContent+=s+'\\n';l.scrollTop=l.scrollHeight;}

var libs=null;
async function loadLibs(){if(libs)return libs;
 var a=await import('https://esm.sh/@yume-chan/adb@2');
 var u=await import('https://esm.sh/@yume-chan/adb-daemon-webusb@2');
 var c=await import('https://esm.sh/@yume-chan/adb-credential-web@2');
 libs={Adb:a.Adb,Transport:a.AdbDaemonTransport,Mgr:u.AdbDaemonWebUsbDeviceManager,Cred:c.default};return libs;}

async function sh(adb,cmd){var out='';try{out=await adb.subprocess.noneProtocol.spawnWaitText(cmd);}catch(e){out='[erro] '+(e&&e.message||e);}logln('$ '+cmd+'\\n'+(out||'').trim());return out||'';}

async function run(){
 $('errbox').classList.add('hide');$('errbox').textContent='';
 $('go').disabled=true;$('go').textContent='Instalando…';
 $('steps').classList.remove('hide');drawSteps();
 var adb=null,transport=null;
 try{
  if(!navigator.usb){throw new Error('Este navegador não tem WebUSB. Use Chrome ou Edge.');}
  var L=await loadLibs();
  var Mgr=L.Mgr.BROWSER;
  if(!Mgr){throw new Error('WebUSB indisponível neste navegador.');}

  // 1) conectar + autenticar
  $('log').classList.remove('hide');
  setStep('conn','run','selecione a central na janela do navegador');
  logln('> pedindo dispositivo USB...');
  var dev=await Mgr.requestDevice();
  if(!dev){throw new Error('Nenhuma central selecionada.');}
  logln('> central: '+(dev.name||'?')+'  serial='+(dev.serial||'?'));
  logln('> reivindicando o cabo (connect)...');
  var conn;
  try{conn=await dev.connect();}
  catch(ce){throw new Error('Não consegui reivindicar o cabo ('+((ce&&ce.name)||'')+': '+((ce&&ce.message)||ce)+'). Se houver ADB instalado neste PC, rode "adb kill-server" (ele rouba o cabo) — ou faça por um celular Android.');}
  logln('> cabo ok; autenticando ADB...');
  var cred=new L.Cred('UpgradeLab');
  var authP=L.Transport.authenticate({serial:dev.serial,connection:conn,credentialStore:cred});
  var TO=28000;
  transport=await Promise.race([authP,new Promise(function(_,rej){setTimeout(function(){rej(new Error('TIMEOUT_AUTH'));},TO);})]).catch(function(ae){
   if(ae&&ae.message==='TIMEOUT_AUTH'){throw new Error('A autenticação ADB não respondeu em '+(TO/1000)+'s. Neste carro o ADB não mostra o pop-up e provavelmente só aceita chaves já conhecidas — a chave nova do navegador foi ignorada em silêncio (é o mesmo motivo de o JConfig conectar e a gente não). Me avisa que eu troco o método de conexão.');}
   throw ae;
  });
  adb=new L.Adb(transport);
  logln('> ADB autenticado.');
  setStep('conn','ok',(dev.name||dev.serial||'central')+' conectada');

  // 2) baixar APK
  setStep('dl','run',apkUrl===APK_TESTE?'canal de teste':'produção');
  var resp=await fetch(apkUrl);
  if(!resp.ok)throw new Error('Não consegui baixar o APK ('+resp.status+').');
  var apk=await resp.arrayBuffer();
  setStep('dl','ok',Math.round(apk.byteLength/1048576)+' MB');

  // 3) push p/ /data/local/tmp
  setStep('push','run');
  var sync=await adb.sync();
  try{await sync.write({filename:'/data/local/tmp/ul.apk',file:new Blob([apk]).stream()});}finally{try{await sync.dispose();}catch(e){}}
  setStep('push','ok');

  // 4) instalar
  setStep('inst','run');
  var oi=await sh(adb,'pm install -r -g -t /data/local/tmp/ul.apk');
  if(/Success/i.test(oi)){setStep('inst','ok');}
  else{ // tenta sem -t
   var oi2=await sh(adb,'pm install -r -g /data/local/tmp/ul.apk');
   if(/Success/i.test(oi2)){setStep('inst','ok');}
   else{setStep('inst','err','veja o log abaixo');throw new Error('Falha ao instalar: '+(oi+' '+oi2).replace(/\\s+/g,' ').slice(0,180));}
  }

  // 5) Device Owner
  setStep('do','run');
  var od=await sh(adb,'dpm set-device-owner '+ADMIN);
  if(/Success/i.test(od)){setStep('do','ok');}
  else{ var od2=await sh(adb,'dpm set-device-owner --user 0 '+ADMIN);
   if(/Success/i.test(od2)){setStep('do','ok');}
   else{setStep('do','err','já havia conta/owner? veja o log');} }

  // 6) permissões (best-effort: cada uma isolada)
  setStep('perm','run');
  var perms=['android.permission.ACCESS_FINE_LOCATION','android.permission.ACCESS_COARSE_LOCATION','android.permission.ACCESS_BACKGROUND_LOCATION','android.permission.READ_EXTERNAL_STORAGE','android.permission.WRITE_EXTERNAL_STORAGE','android.permission.CAMERA','android.permission.RECORD_AUDIO','android.permission.READ_PHONE_STATE','android.permission.POST_NOTIFICATIONS'];
  for(var i=0;i<perms.length;i++){await sh(adb,'pm grant '+PKG+' '+perms[i]);}
  var ops=['SYSTEM_ALERT_WINDOW','REQUEST_INSTALL_PACKAGES','MANAGE_EXTERNAL_STORAGE','GET_USAGE_STATS','RUN_IN_BACKGROUND','RUN_ANY_IN_BACKGROUND'];
  for(var j=0;j<ops.length;j++){await sh(adb,'appops set '+PKG+' '+ops[j]+' allow');}
  await sh(adb,'dumpsys deviceidle whitelist +'+PKG);
  await sh(adb,'cmd appops set '+PKG+' MANAGE_EXTERNAL_STORAGE allow');
  setStep('perm','ok','app pronto; os apps da loja recebem localização pelo próprio app (Device Owner)');

  // 7) iniciar
  setStep('start','run');
  await sh(adb,'monkey -p '+PKG+' -c android.intent.category.LAUNCHER 1');
  await sh(adb,'rm -f /data/local/tmp/ul.apk');
  setStep('start','ok');

  $('done').classList.remove('hide');
  $('go').classList.add('hide');$('again').classList.remove('hide');
 }catch(e){
  var msg=(e&&e.message)||String(e);
  $('errbox').classList.remove('hide');$('errbox').textContent='Não deu certo: '+msg+'\\n\\nDicas: confirme a depuração na tela do carro, o cabo de DADOS na porta do CarPlay, e a senha de engenharia (ADB ligado). Reconecte o cabo e tente de novo.';
  $('go').disabled=false;$('go').textContent='Tentar de novo';
 }finally{
  try{if(adb)await adb.close();}catch(e){}
 }
}
$('go').onclick=run;
$('again').onclick=function(){location.reload();};
</script>
</div></body></html>`;
