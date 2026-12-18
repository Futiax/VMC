package ovh.futiax.minecraftvideo.pcm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

// Simulateur hors jeu du POC "pcm" : ce que le client entendrait, sans lancer le jeu.
//
// 1. Meme chaine que PcmPoc.readLoop : ffmpeg (PcmAnalyzer.NORMALIZE, mono 32 kHz), puis le VRAI
//    PcmAnalyzer (compile depuis src/main/java) donne une trame de voix par tick de 50 ms.
// 2. Rendu a 48 kHz de chaque voix, selon --model :
//    client : ce que fait le moteur de son du client. Le grain .ogg du pack est joue a la vitesse
//             pitch (OpenAL AL_PITCH reechantillonne : un grain a pitch 1,41 dure 71 ms, a 0,71
//             141 ms), phase 0 a chaque grain, variante de bruit tiree au hasard, volume borne a
//             [0, 1]. Depart au tick + gigue reseau (--jitter-ms) arrondi a l'image client
//             suivante (--client-fps : les paquets sont traites sur le thread de rendu).
//    ideal  : ce que suppose PcmAnalyzer. Sinusoide a la frequence visee sur exactement 100 ms,
//             phase aleatoire, depart pile au tick. La limite de la methode elle-meme.
// 3. ref.wav = la source normalisee telle que l'analyse la voit, retardee de la latence du
//    vocodeur (fenetre de 4096 points + demi-grain = 64 ms) pour s'ecouter et se comparer en A/B
//    avec sim.wav. Distance spectrale (tiers d'octave, 40 ms) apres egalisation du niveau global.
//
//   tools/pcm/sim.sh <source> [--out DIR] [--model client|ideal] [--voices 24] [--gain 1]
//                    [--start S] [--seconds S] [--jitter-ms 0] [--client-fps 60]
//                    [--grains DIR] [--seed 1]
public final class PcmSim {

    static final int OUT_RATE = 48000;
    static final double TICK = 0.05;
    // fenetre d'analyse centree a (N/2 - HOP) echantillons avant le tick, grain centre 50 ms apres
    static final double LATENCY = (PcmAnalyzer.N / 2.0 - PcmAnalyzer.HOP) / PcmAnalyzer.RATE + TICK;
    static final double GRAIN = 0.1;
    static final int NB = 25;                       // tiers d'octave 50 Hz * 2^(b/3) -> 12,7 kHz

    public static void main(String[] argv) throws Exception {
        Map<String, String> opt = new HashMap<>();
        String source = null;
        for (int i = 0; i < argv.length; i++) {
            if (argv[i].startsWith("--")) {
                opt.put(argv[i].substring(2), argv[++i]);
            } else {
                source = argv[i];
            }
        }
        if (source == null) {
            System.err.println("usage : PcmSim <source> [--out DIR] [--model client|ideal] [--voices 24] [--gain 1]"
                    + " [--start S] [--seconds S] [--jitter-ms 0] [--client-fps 60] [--grains DIR] [--seed 1]");
            System.exit(2);
        }
        Path out = Path.of(opt.getOrDefault("out", "tools/pcm/out/sim"));
        String model = opt.getOrDefault("model", "client");
        int voices = Integer.parseInt(opt.getOrDefault("voices", "24"));
        double gain = Double.parseDouble(opt.getOrDefault("gain", "1"));
        double jitter = Double.parseDouble(opt.getOrDefault("jitter-ms", "0")) / 1000;
        double clientFps = Double.parseDouble(opt.getOrDefault("client-fps", "60"));
        Path grains = Path.of(opt.getOrDefault("grains", "pack/assets/vmc/sounds/pcm"));
        Random rng = new Random(Long.parseLong(opt.getOrDefault("seed", "1")));
        if (!model.equals("client") && !model.equals("ideal")) {
            throw new IllegalArgumentException("--model client|ideal");
        }
        Files.createDirectories(out);

        // 1. decodage + analyse, comme PcmPoc.readLoop
        List<String> cmd = new ArrayList<>(List.of("ffmpeg", "-v", "error", "-nostdin"));
        if (opt.containsKey("start")) cmd.addAll(List.of("-ss", opt.get("start")));
        cmd.addAll(List.of("-i", source));
        if (opt.containsKey("seconds")) cmd.addAll(List.of("-t", opt.get("seconds")));
        cmd.addAll(List.of("-vn", "-af", PcmAnalyzer.NORMALIZE, "-ac", "1",
                "-ar", String.valueOf(PcmAnalyzer.RATE), "-f", "f32le", "-"));
        float[] src = decode(cmd);
        PcmAnalyzer an = new PcmAnalyzer();
        List<List<PcmAnalyzer.Voice>> frames = new ArrayList<>();
        float[] hop = new float[PcmAnalyzer.HOP];
        for (int o = 0; o + PcmAnalyzer.HOP <= src.length; o += PcmAnalyzer.HOP) {
            System.arraycopy(src, o, hop, 0, PcmAnalyzer.HOP);
            frames.add(an.push(hop, voices, gain));
        }

        // 2. rendu
        Map<String, float[][]> bank = model.equals("client") ? loadGrains(grains) : null;
        int total = (int) ((frames.size() * TICK + 0.5) * OUT_RATE);
        float[] sim = new float[total];
        List<double[]> spans = new ArrayList<>();          // [debut, fin] de chaque son, en s
        long tones = 0, noises = 0, clipped = 0;
        for (int i = 0; i < frames.size(); i++) {
            double start = i * TICK;
            if (model.equals("client")) {
                start += jitter * Math.abs(rng.nextGaussian());
                start = Math.ceil(start * clientFps - 1e-9) / clientFps;
            }
            for (PcmAnalyzer.Voice v : frames.get(i)) {
                boolean tone = v.sound().startsWith("vmc:pcm.t");
                if (tone) tones++; else noises++;
                if (v.volume() >= 1f) clipped++;
                float vol = Math.max(0f, Math.min(1f, v.volume()));
                int at = (int) Math.round(start * OUT_RATE);
                double len;
                if (model.equals("client")) {
                    float[][] variants = bank.get(v.sound());
                    float[] g = variants[rng.nextInt(variants.length)];
                    double p = Math.max(0.5, Math.min(2.0, v.pitch()));
                    len = g.length / p / OUT_RATE;
                    for (int n = 0; at + n < total; n++) {
                        double pos = n * p;
                        int k = (int) pos;
                        if (k + 1 >= g.length) break;
                        double fr = pos - k;
                        sim[at + n] += vol * (float) (g[k] * (1 - fr) + g[k + 1] * fr);
                    }
                } else if (tone) {
                    int idx = Integer.parseInt(v.sound().substring("vmc:pcm.t".length()));
                    double f = PcmAnalyzer.BASE_HZ * Math.pow(2, idx / 2.0) * v.pitch();
                    int L = (int) (GRAIN * OUT_RATE);
                    double ph = rng.nextDouble() * 2 * Math.PI;
                    len = GRAIN;
                    for (int n = 0; n < L && at + n < total; n++) {
                        double w = Math.sin(Math.PI * (n + 0.5) / L);
                        sim[at + n] += (float) (vol * PcmAnalyzer.TONE_AMP * w
                                * Math.sin(2 * Math.PI * f * n / OUT_RATE + ph));
                    }
                } else {
                    len = GRAIN;
                    addIdealNoise(sim, at, vol, Integer.parseInt(v.sound().substring("vmc:pcm.n".length())), rng);
                }
                spans.add(new double[] {start, start + len});
            }
        }

        // 3. reference alignee, metriques, fichiers
        float[] ref = shift(resample(src, PcmAnalyzer.RATE, OUT_RATE), (int) Math.round(LATENCY * OUT_RATE), total);
        writeWav(out.resolve("sim.wav"), sim);
        writeWav(out.resolve("ref.wav"), ref);
        double[] lsd = spectralDistance(ref, sim);
        float peak = 0;
        for (float s : sim) peak = Math.max(peak, Math.abs(s));
        System.out.printf(Locale.ROOT, "%s : %.1f s, %d ticks, modele %s, %d voix, gain %.2f%n",
                source, frames.size() * TICK, frames.size(), model, voices, gain);
        System.out.printf(Locale.ROOT, "  sons par tick : %.1f tons + %.1f bruits, volume borne a 1 : %.1f %%%n",
                (double) tones / frames.size(), (double) noises / frames.size(),
                100.0 * clipped / Math.max(1, tones + noises));
        System.out.printf(Locale.ROOT, "  sons simultanes au plus : %d (le client en joue ~247)%n", maxOverlap(spans));
        System.out.printf(Locale.ROOT, "  crete sim : %.2f%s, niveau sim - ref : %+.1f dB%n",
                peak, peak > 1 ? " (SATURE)" : "", lsd[1]);
        System.out.printf(Locale.ROOT, "  distance spectrale (tiers d'octave, niveau egalise) : %.2f dB%n", lsd[0]);
        StringBuilder prof = new StringBuilder("  sim - ref par tiers d'octave (dB) :");
        for (int b = 0; b < NB; b += 3) {
            prof.append(String.format(Locale.ROOT, " %s %+.0f", hz(50 * Math.pow(2, b / 3.0)), lsd[2 + b]));
        }
        System.out.println(prof);
        System.out.println("  -> " + out.resolve("ref.wav") + " / " + out.resolve("sim.wav"));
    }

    // ---------------------------------------------------------------- rendu ideal du bruit

    // Bruit de la bande, fenetre sinus de 100 ms, au niveau RMS fenetre de NOISE_RMS (cf gen_grains.py).
    private static void addIdealNoise(float[] out, int at, float vol, int band, Random rng) {
        int L = (int) (GRAIN * OUT_RATE);
        double c = PcmAnalyzer.BANDS[band], df = 1 / GRAIN;
        double[] x = new double[L];
        for (int k = (int) Math.ceil(c / Math.sqrt(2) / df); k * df <= c * Math.sqrt(2); k++) {
            double ph = rng.nextDouble() * 2 * Math.PI, step = 2 * Math.PI * k / L;
            for (int n = 0; n < L; n++) x[n] += Math.cos(step * n + ph);
        }
        double e = 0, ew = 0;
        for (int n = 0; n < L; n++) {
            double w = Math.sin(Math.PI * (n + 0.5) / L);
            x[n] *= w;
            e += x[n] * x[n];
            ew += w * w;
        }
        double scale = vol * PcmAnalyzer.NOISE_RMS * Math.sqrt(ew / e);
        for (int n = 0; n < L && at + n < out.length; n++) out[at + n] += (float) (x[n] * scale);
    }

    // ---------------------------------------------------------------- grains

    // id de son -> variantes, decodees a OUT_RATE (comme le client reechantillonne vers sa sortie)
    private static Map<String, float[][]> loadGrains(Path dir) throws IOException {
        Map<String, float[][]> bank = new HashMap<>();
        for (int k = 0; k < PcmAnalyzer.TONES; k++) {
            String name = String.format(Locale.ROOT, "t%02d", k);
            bank.put("vmc:pcm." + name, new float[][] {grain(dir.resolve(name + ".ogg"))});
        }
        for (int b = 0; b < PcmAnalyzer.BANDS.length; b++) {
            List<float[]> v = new ArrayList<>();
            for (int i = 0; Files.exists(dir.resolve("n" + b + "_" + i + ".ogg")); i++) {
                v.add(grain(dir.resolve("n" + b + "_" + i + ".ogg")));
            }
            if (v.isEmpty()) throw new IOException("aucune variante n" + b + "_*.ogg dans " + dir);
            bank.put("vmc:pcm.n" + b, v.toArray(new float[0][]));
        }
        return bank;
    }

    private static float[] grain(Path f) throws IOException {
        if (!Files.exists(f)) throw new IOException("grain manquant : " + f);
        return decode(List.of("ffmpeg", "-v", "error", "-nostdin", "-i", f.toString(),
                "-ac", "1", "-ar", String.valueOf(OUT_RATE), "-f", "f32le", "-"));
    }

    // ---------------------------------------------------------------- mesures

    // {distance spectrale moyenne en dB, niveau sim - ref en dB, puis sim - ref par bande en dB}. Tiers d'octave de 50 Hz a 12,5 kHz,
    // trames de 40 ms ; seules les trames ou la ref depasse -50 dB sous son maximum comptent.
    static double[] spectralDistance(float[] ref, float[] sim) {
        int F = 2048, H = OUT_RATE / 25;
        List<double[]> er = new ArrayList<>(), es = new ArrayList<>();
        for (int o = 0; o + F <= Math.min(ref.length, sim.length); o += H) {
            er.add(bands(ref, o, F));
            es.add(bands(sim, o, F));
        }
        double totR = 0, totS = 0, maxR = 0;
        for (int i = 0; i < er.size(); i++) {
            double r = sum(er.get(i)), s = sum(es.get(i));
            totR += r;
            totS += s;
            maxR = Math.max(maxR, r);
        }
        double level = 10 * Math.log10((totS + 1e-30) / (totR + 1e-30));
        double norm = Math.pow(10, -level / 10), acc = 0;
        double[] profR = new double[NB], profS = new double[NB];
        int used = 0;
        for (int i = 0; i < er.size(); i++) {
            if (sum(er.get(i)) < maxR * 1e-5) continue;
            double d = 0;
            double[] r = er.get(i), s = es.get(i);
            // plancher a -30 dB sous l'energie de la trame : une bande vide de la ref ne compte que
            // si la sim y met quelque chose d'audible a cote du reste
            double floor = sum(r) * 1e-3;
            for (int b = 0; b < r.length; b++) {
                double x = 10 * Math.log10((s[b] * norm + floor) / (r[b] + floor));
                d += x * x;
                profR[b] += r[b];
                profS[b] += s[b] * norm;
            }
            acc += Math.sqrt(d / r.length);
            used++;
        }
        double[] res = new double[2 + NB];
        res[0] = used == 0 ? 0 : acc / used;
        res[1] = level;
        for (int b = 0; b < NB; b++) res[2 + b] = 10 * Math.log10((profS[b] + 1e-30) / (profR[b] + 1e-30));
        return res;
    }

    private static double[] bands(float[] x, int o, int F) {
        double[] re = new double[F], im = new double[F];
        for (int n = 0; n < F; n++) re[n] = x[o + n] * (0.5 - 0.5 * Math.cos(2 * Math.PI * n / F));
        PcmAnalyzer.fft(re, im);
        int nb = NB;
        double[] e = new double[nb];
        for (int k = 1; k < F / 2; k++) {
            double f = (double) k * OUT_RATE / F;
            int b = (int) Math.round(3 * Math.log(f / 50) / Math.log(2));
            if (b >= 0 && b < nb) e[b] += re[k] * re[k] + im[k] * im[k];
        }
        return e;
    }

    private static String hz(double f) {
        return f < 1000 ? String.valueOf(Math.round(f)) : Math.round(f / 100) / 10.0 + "k";
    }

    private static double sum(double[] a) {
        double s = 0;
        for (double v : a) s += v;
        return s;
    }

    private static int maxOverlap(List<double[]> spans) {
        List<double[]> ev = new ArrayList<>();
        for (double[] s : spans) {
            ev.add(new double[] {s[0], 1});
            ev.add(new double[] {s[1], -1});
        }
        ev.sort((a, b) -> a[0] != b[0] ? Double.compare(a[0], b[0]) : Double.compare(a[1], b[1]));
        int cur = 0, max = 0;
        for (double[] e : ev) {
            cur += (int) e[1];
            max = Math.max(max, cur);
        }
        return max;
    }

    // ---------------------------------------------------------------- E/S

    private static float[] decode(List<String> cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] raw;
        try (InputStream in = p.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            in.transferTo(bo);
            raw = bo.toByteArray();
        }
        try {
            if (p.waitFor() != 0) throw new IOException("ffmpeg a echoue : " + String.join(" ", cmd));
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
        float[] out = new float[raw.length / 4];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out);
        return out;
    }

    private static float[] resample(float[] x, int from, int to) {
        float[] y = new float[(int) ((long) x.length * to / from)];
        for (int n = 0; n < y.length; n++) {
            double pos = (double) n * from / to;
            int k = (int) pos;
            double fr = pos - k;
            float a = x[Math.min(k, x.length - 1)], b = x[Math.min(k + 1, x.length - 1)];
            y[n] = (float) (a * (1 - fr) + b * fr);
        }
        return y;
    }

    private static float[] shift(float[] x, int delay, int length) {
        float[] y = new float[length];
        for (int n = delay; n < length && n - delay < x.length; n++) y[n] = x[n - delay];
        return y;
    }

    static void writeWav(Path f, float[] x) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(44 + x.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + x.length * 2).put("WAVE".getBytes());
        b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(OUT_RATE).putInt(OUT_RATE * 2).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes()).putInt(x.length * 2);
        for (float v : x) b.putShort((short) Math.round(Math.max(-1, Math.min(1, v)) * 32767));
        try (OutputStream o = Files.newOutputStream(f)) {
            o.write(b.array());
        }
    }
}
