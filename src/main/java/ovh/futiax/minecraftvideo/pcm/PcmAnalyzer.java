package ovh.futiax.minecraftvideo.pcm;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// Analyse du son "pcm", sans Bukkit : la meme classe tourne dans le plugin (PcmFeed, pour le son
// des videos et /mcdata pcm du plugin MCDATA) et dans le simulateur hors jeu (tools/pcm/PcmSim.java), qui rejoue ses
// trames comme le ferait le client.
//
// Le pack contient des grains de 100 ms (assets/vmc/sounds/pcm, fenetre sinus, generes par
// tools/pcm/gen_grains.py) :
//   pcm.t00..t15  sinusoides de 55 Hz a ~10 kHz, une par demi-octave, amplitude 0,3
//   pcm.n0..n5    bruit filtre en bande d'octave (250 Hz .. 8 kHz), RMS 0,1, 4 variantes
// La source est decodee par ffmpeg (mono 32 kHz, filtre NORMALIZE) ; une FFT de 4096 points tous
// les 50 ms (un tick) donne, pour chaque tick :
//   - les N pics les plus forts du spectre : le grain de ton le plus proche, avec pitch = f / base
//     (0,71..1,41) et volume = amplitude du pic / 0,3 ;
//   - l'energie restante de chaque bande d'octave (consonnes, souffle, percussions) : un grain de
//     bruit de la bande.
// Les grains durent 2 ticks et se recouvrent a moitie : sin^2 + cos^2 = 1, le niveau reste
// constant d'un tick a l'autre (en puissance : les phases ne sont pas suivies).
//
// Fenetre glissante de N echantillons, une analyse par HOP. Pas thread-safe (une par session).
public final class PcmAnalyzer {

    static final int RATE = 32000, HOP = RATE / 20, N = 4096;
    static final int TONES = 16;
    static final double BASE_HZ = 55;
    static final double[] BANDS = {250, 500, 1000, 2000, 4000, 8000};
    static final double TONE_AMP = 0.3, NOISE_RMS = 0.1;
    // Normalisation dynamique : les sources sont souvent a -25 dB, ce qui enterrerait la plupart
    // des voix sous le seuil de volume du client. Fenetres de 150 ms, gain jusqu'a x15.
    static final String NORMALIZE = "dynaudnorm=f=150:g=15:m=15";

    public record Voice(String sound, float volume, float pitch) {}

    private final float[] buf = new float[N];
    private final double[] re = new double[N], im = new double[N], mag2 = new double[N / 2];
    private final boolean[] taken = new boolean[N / 2];
    private static final double[] HANN = new double[N];
    private static final String[] TONE_IDS = new String[TONES], NOISE_IDS = new String[BANDS.length];

    static {
        for (int i = 0; i < N; i++) {
            HANN[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / N);
        }
        for (int k = 0; k < TONES; k++) {
            TONE_IDS[k] = String.format(Locale.ROOT, "vmc:pcm.t%02d", k);
        }
        for (int b = 0; b < BANDS.length; b++) {
            NOISE_IDS[b] = "vmc:pcm.n" + b;
        }
    }

    List<Voice> push(float[] hop, int voices, double gain) {
        System.arraycopy(buf, HOP, buf, 0, N - HOP);
        System.arraycopy(hop, 0, buf, N - HOP, HOP);
        for (int i = 0; i < N; i++) {
            re[i] = buf[i] * HANN[i];
            im[i] = 0;
        }
        fft(re, im);
        for (int k = 0; k < N / 2; k++) {
            mag2[k] = re[k] * re[k] + im[k] * im[k];
            taken[k] = false;
        }
        List<Voice> out = new ArrayList<>(voices + BANDS.length);

        // pics : maxima locaux de 50 Hz a 11 kHz, les plus forts d'abord
        int kmin = Math.max(2, (int) (50.0 * N / RATE)), kmax = Math.min(N / 2 - 2, (int) (11000.0 * N / RATE));
        List<Integer> peaks = new ArrayList<>();
        for (int k = kmin; k <= kmax; k++) {
            if (mag2[k] > mag2[k - 1] && mag2[k] >= mag2[k + 1] && mag2[k] > 1e-9) {
                peaks.add(k);
            }
        }
        peaks.sort((a, b) -> Double.compare(mag2[b], mag2[a]));
        int n = 0;
        for (int k : peaks) {
            if (n >= voices) {
                break;
            }
            if (taken[k]) {
                continue;
            }
            double a = Math.log(mag2[k - 1] + 1e-20), b = Math.log(mag2[k] + 1e-20), c = Math.log(mag2[k + 1] + 1e-20);
            double den = a - 2 * b + c;
            double p = Math.abs(den) < 1e-12 ? 0 : 0.5 * (a - c) / den;
            p = Math.max(-0.5, Math.min(0.5, p));
            double peakLog = b - 0.25 * (a - c) * p;           // log |X|^2 interpole
            double amp = 4 * Math.sqrt(Math.exp(peakLog)) / N; // fenetre de Hann : |X| = A.N/4
            double f = (k + p) * RATE / N;
            for (int j = Math.max(0, k - 3); j <= Math.min(N / 2 - 1, k + 3); j++) {
                taken[j] = true;
            }
            n++;
            float vol = (float) Math.min(1.0, amp * gain / TONE_AMP);
            if (vol < 0.003f) {
                continue;
            }
            int idx = (int) Math.round(2 * log2(f / BASE_HZ));
            idx = Math.max(0, Math.min(TONES - 1, idx));
            float pitch = (float) Math.max(0.5, Math.min(2.0, f / (BASE_HZ * Math.pow(2, idx / 2.0))));
            out.add(new Voice(TONE_IDS[idx], vol, pitch));
        }

        // bruit : energie hors pics par bande d'octave (Parseval, Hann : moyenne de w^2 = 3/8)
        for (int bnd = 0; bnd < BANDS.length; bnd++) {
            int lo = (int) Math.ceil(BANDS[bnd] / Math.sqrt(2) * N / RATE);
            int hi = Math.min(N / 2 - 1, (int) Math.floor(BANDS[bnd] * Math.sqrt(2) * N / RATE));
            double e = 0;
            for (int k = lo; k <= hi; k++) {
                if (!taken[k]) {
                    e += mag2[k];
                }
            }
            double rms = Math.sqrt(2 * e / ((double) N * N * 0.375));
            float vol = (float) Math.min(1.0, rms * gain / NOISE_RMS);
            if (vol >= 0.01f) {
                out.add(new Voice(NOISE_IDS[bnd], vol, 1f));
            }
        }
        return out;
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    // FFT radix-2 en place
    static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            double wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int u = i + k, v = i + k + len / 2;
                    double vr = re[v] * cr - im[v] * ci, vi = re[v] * ci + im[v] * cr;
                    re[v] = re[u] - vr; im[v] = im[u] - vi;
                    re[u] += vr; im[u] += vi;
                    double ncr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = ncr;
                }
            }
        }
    }
}
