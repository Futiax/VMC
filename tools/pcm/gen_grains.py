#!/usr/bin/env python3
# Grains du POC "pcm" (PcmAnalyzer) : 16 sinusoides et 6 bandes de bruit de 100 ms, fenetre sinus.
# Python standard + ffmpeg (libvorbis), comme tools/vmc_decode.py : pas de numpy.
#
#   pcm.t00..t15  sinus de 55 * 2^(k/2) Hz, amplitude TONE_AMP (0,3)
#   pcm.n0..n5    bruit en bande d'octave centree sur 250 .. 8000 Hz, au niveau d'un bruit de RMS
#                 NOISE_RMS (0,1) fenetre, VARIANTS variantes (le client en tire une au hasard)
#
# Fenetre sinus : sin(pi (n + 0,5) / L). Deux grains decales d'une demi-duree font sin^2 + cos^2 = 1
# en puissance, ce que suppose PcmAnalyzer (phases non suivies d'un grain a l'autre).
# Le bruit est synthetise dans le domaine frequentiel (une sinusoide par case de 10 Hz de la bande,
# phase aleatoire, amplitude egale), fenetre, puis remis au niveau exact : les variantes ont toutes
# le meme niveau (avec 18 cases seulement a 250 Hz, un bruit filtre au hasard varie de plusieurs dB
# d'une variante a l'autre : c'etait le cas des grains d'origine, n0_0 a +4 dB de n0_1).
#
# PAD echantillons de silence avant et apres la fenetre : les decodeurs Vorbis rognent les bords
# (ffmpeg perd les 128 derniers echantillons d'un ogg de 4410). Sans marge, le grain est coupe a
# ~9 % de son amplitude : un clic large bande a chaque grain, 20 fois par seconde et par voix.
#
#   python3 tools/pcm/gen_grains.py [--out DIR]     grains + sounds.json dans DIR
#                                                   (defaut tools/pcm/out/grains)
#   python3 tools/pcm/gen_grains.py --install       ecrit dans pack/assets/vmc (change pack.id)
#
# Les constantes doivent rester celles de PcmAnalyzer.java (TONES, BASE_HZ, BANDS, TONE_AMP,
# NOISE_RMS).

import argparse, json, math, os, random, struct, subprocess, sys, tempfile

SR = 44100
L = SR // 10                     # 100 ms = 2 ticks
PAD = 256                        # ~6 ms de silence de chaque cote (rognage des decodeurs)
TONES = 16
BASE_HZ = 55.0
BANDS = [250, 500, 1000, 2000, 4000, 8000]
TONE_AMP = 0.3
NOISE_RMS = 0.1
VARIANTS = 4
VORBIS_Q = "6"

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))


def window():
    return [math.sin(math.pi * (n + 0.5) / L) for n in range(L)]


def tone(k):
    f = BASE_HZ * 2 ** (k / 2)
    w = window()
    return [TONE_AMP * math.sin(2 * math.pi * f * n / SR) * w[n] for n in range(L)]


def noise(band, seed):
    rng = random.Random(seed)
    lo, hi = BANDS[band] / math.sqrt(2), BANDS[band] * math.sqrt(2)
    df = SR / L                                       # 10 Hz
    bins = [k for k in range(1, L // 2) if lo <= k * df <= hi]
    x = [0.0] * L
    for k in bins:
        ph = rng.uniform(0, 2 * math.pi)
        step = 2 * math.pi * k / L
        for n in range(L):
            x[n] += math.cos(step * n + ph)
    # niveau fixe APRES la fenetre (c'est cette energie que le client joue) : NOISE_RMS * rms(w)
    w = window()
    x = [x[n] * w[n] for n in range(L)]
    target = NOISE_RMS * math.sqrt(sum(v * v for v in w) / L)
    rms = math.sqrt(sum(v * v for v in x) / L)
    return [v * target / rms for v in x]


def write_ogg(samples, path):
    samples = [0.0] * PAD + samples + [0.0] * PAD
    peak = max(abs(v) for v in samples)
    if peak >= 1.0:
        sys.exit(f"{path} : crete {peak:.3f} >= 1, le grain saturerait")
    with tempfile.NamedTemporaryFile(suffix=".f32", delete=False) as tmp:
        tmp.write(struct.pack(f"<{len(samples)}f", *samples))
    try:
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "f32le", "-ar", str(SR), "-ac", "1",
                        "-i", tmp.name, "-c:a", "libvorbis", "-q:a", VORBIS_Q, path], check=True)
    finally:
        os.unlink(tmp.name)


def sounds_json():
    out = {}
    for k in range(TONES):
        out[f"pcm.t{k:02d}"] = {"sounds": [{"name": f"vmc:pcm/t{k:02d}", "preload": True}]}
    for b in range(len(BANDS)):
        out[f"pcm.n{b}"] = {"sounds": [{"name": f"vmc:pcm/n{b}_{i}", "preload": True}
                                       for i in range(VARIANTS)]}
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(HERE, "out", "grains"))
    ap.add_argument("--install", action="store_true", help="ecrire dans pack/assets/vmc")
    a = ap.parse_args()
    root = os.path.join(REPO, "pack", "assets", "vmc") if a.install else a.out
    snd = os.path.join(root, "sounds", "pcm")
    os.makedirs(snd, exist_ok=True)
    for k in range(TONES):
        write_ogg(tone(k), os.path.join(snd, f"t{k:02d}.ogg"))
    for b in range(len(BANDS)):
        for i in range(VARIANTS):
            write_ogg(noise(b, 1000 * b + i), os.path.join(snd, f"n{b}_{i}.ogg"))
    with open(os.path.join(root, "sounds.json"), "w") as f:
        json.dump(sounds_json(), f, indent=2)
        f.write("\n")
    print(f"{TONES} tons + {len(BANDS) * VARIANTS} bruits -> {root}")


if __name__ == "__main__":
    main()
