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
    idx = {}
    for i, f in enumerate(frases):
        k = norm(f)
        if not k or k in idx: continue
        arq = "v%03d.wav" % i
        caminho = os.path.join(saida, arq)
        with wave.open(caminho, "wb") as w:
            if hasattr(voz, "synthesize_wav"): voz.synthesize_wav(f, w)
            else: voz.synthesize(f, w)
        idx[k] = arq
    with open(os.path.join(saida, "index.json"), "w", encoding="utf-8") as fp:
        json.dump(idx, fp, ensure_ascii=False)
    print("falas geradas:", len(idx))

if __name__ == "__main__":
    main()
