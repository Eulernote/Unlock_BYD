#!/usr/bin/env python3
"""v172 — gera as falas prontas da voz Razo (Piper) para o app. Roda na CI antes do gradle.

Uso: python3 voz/gerar.py <modelo.onnx> <config.json> <pasta_saida> [catalog_url]
Saída: <pasta>/index.json  {"chave normalizada": "arquivo.wav"}  +  os .wav (22050 Hz, mono, 16 bit)
"""
import json, os, re, sys, unicodedata, urllib.request, wave

def norm(t):
    t = unicodedata.normalize("NFD", t.lower())
    t = "".join(c for c in t if unicodedata.category(c) != "Mn")
    t = re.sub(r"[^a-z0-9 ]+", " ", t)
    return re.sub(r"\s+", " ", t).strip()

# Como a voz deve FALAR nomes em inglês (o texto do app não muda; só o que a Razo pronuncia).
PRONUNCIA = [
    (r"\bYouTube Music\b", "Iutúbi Miúzic"), (r"\bYouTube\b", "Iutúbi"), (r"\bWaze\b", "Uêiz"),
    (r"\bSpotify\b", "Spotifái"), (r"\bWhatsApp\b", "Uátsap"), (r"\bNetflix\b", "Nétflix"),
    (r"\bGoogle Maps\b", "Gúgou Méps"), (r"\bGoogle\b", "Gúgou"), (r"\bPrime Video\b", "Práime Vídeo"),
    (r"\bDisney\+?", "Dísnei"), (r"\bDeezer\b", "Dízer"), (r"\bTwitch\b", "Tuítch"), (r"\bTikTok\b", "Tiquitóqui"),
    (r"\bUber\b", "Úber"), (r"\biFood\b", "Ai Fúd"), (r"\bHBO Max\b", "Agá Bê Ó Méx"), (r"\bMax\b", "Méx"),
    (r"\bAmazon Music\b", "Amazon Miúzic"), (r"\bApple Music\b", "Épou Miúzic"), (r"\bPluto TV\b", "Plúto Tê Vê"),
    (r"\bCrunchyroll\b", "Crantchirol"), (r"\bTelegram\b", "Télegram"), (r"\bChrome\b", "Crôume"),
    (r"\bRadarbot\b", "Rádar Bót"), (r"\bApp\b", "Ép"), (r"\bPlay\b", "Plêi"), (r"\bMusic\b", "Miúzic"),
]

def falado(t):
    for a, b in PRONUNCIA:
        t = re.sub(a, b, t, flags=re.IGNORECASE)
    return t

def main():
    modelo, config, saida = sys.argv[1], sys.argv[2], sys.argv[3]
    cat_url = sys.argv[4] if len(sys.argv) > 4 else ""
    from piper import PiperVoice
    voz = PiperVoice.load(modelo, config_path=config)
    os.makedirs(saida, exist_ok=True)
    frases = []
    base = os.path.dirname(os.path.abspath(__file__))
    for ln in open(os.path.join(base, "frases.txt"), encoding="utf-8"):
        ln = ln.strip()
        if ln and not ln.startswith("#"): frases.append(ln)
    for n in range(1, 33): frases.append(str(n))          # números (temperatura 16–32, ventilação 1–7)
    nomes = ["Waze", "YouTube", "YouTube Music", "Spotify", "WhatsApp", "Netflix", "Google Maps", "Telegram"]
    if cat_url:
        try:
            req = urllib.request.Request(cat_url, headers={"User-Agent": "Mozilla/5.0 (Linux; Android 10) UpgradeLab-CI"})
            j = json.load(urllib.request.urlopen(req, timeout=30))
            for a in j.get("apps", []):
                nm = (a.get("name") or "").strip()
                if nm and not (a.get("lock_url") or "").strip(): nomes.append(nm)
        except Exception as e:
            print("catálogo indisponível:", e)
    frases += nomes
    # frases inteiras (soam naturais; melhor que juntar "Abrindo o" + nome)
    frases += ["Abrindo o %s." % n for n in nomes]
    idx = {}
    for i, f in enumerate(frases):
        k = norm(f)
        if not k or k in idx: continue
        arq = "v%03d.wav" % i
        caminho = os.path.join(saida, arq)
        with wave.open(caminho, "wb") as w:
            if hasattr(voz, "synthesize_wav"): voz.synthesize_wav(falado(f), w)
            else: voz.synthesize(falado(f), w)
        idx[k] = arq
    with open(os.path.join(saida, "index.json"), "w", encoding="utf-8") as fp:
        json.dump(idx, fp, ensure_ascii=False)
    print("falas geradas:", len(idx))

if __name__ == "__main__":
    main()
