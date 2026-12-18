package ovh.futiax.minecraftvideo.pcm;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.DoubleSupplier;

// Decodage + analyse d'une source pour le son "pcm" (sans mod) : ffmpeg (mono 32 kHz, filtre
// PcmAnalyzer.NORMALIZE) sur un thread, une trame de voix par tick de 50 ms dans une file bornee.
// File pleine = ffmpeg freine par son pipe, rien ne decode en avance au-dela de la capacite.
// Sert au son des videos et des directs (PcmPlayback), et a /mcdata pcm du plugin MCDATA (API publique).
//
// Le chemin est lu tel quel par ffmpeg (fichier local du cache, ou chemin/URL fourni) ; la gestion
// du cache reste a l'appelant. Ferme par close(), idempotent.
public final class PcmFeed {

    public static final int DEFAULT_VOICES = 24, MAX_VOICES = 48;

    private final BlockingQueue<List<PcmAnalyzer.Voice>> queue;
    private final Process process;
    private final Thread reader;
    private volatile boolean closed, finished;
    private volatile String error;

    // offsetMillis > 0 : -ss avant -i (seek rapide, comme AudioStream). gain relu a chaque trame.
    public PcmFeed(String ffmpegPath, String path, long offsetMillis, int voices, DoubleSupplier gain,
                   int capacity) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(ffmpegPath, "-v", "error", "-nostdin"));
        if (offsetMillis > 0) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.3f", offsetMillis / 1000.0));
        }
        cmd.addAll(List.of("-i", path, "-vn", "-af", PcmAnalyzer.NORMALIZE, "-ac", "1",
                "-ar", String.valueOf(PcmAnalyzer.RATE), "-f", "s16le", "-"));
        this.queue = new ArrayBlockingQueue<>(Math.max(1, capacity));
        this.process = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        int v = Math.max(1, Math.min(MAX_VOICES, voices));
        this.reader = new Thread(() -> readLoop(v, gain), "MCDATA-pcm-feed");
        reader.setDaemon(true);
        reader.start();
    }

    private void readLoop(int voices, DoubleSupplier gain) {
        PcmAnalyzer an = new PcmAnalyzer();
        byte[] raw = new byte[PcmAnalyzer.HOP * 2];
        float[] hop = new float[PcmAnalyzer.HOP];
        try (DataInputStream din = new DataInputStream(process.getInputStream())) {
            while (!closed) {
                try {
                    din.readFully(raw);
                } catch (EOFException eof) {
                    break;
                }
                for (int i = 0; i < hop.length; i++) {
                    hop[i] = (short) ((raw[2 * i] & 0xFF) | (raw[2 * i + 1] << 8)) / 32768f;
                }
                queue.put(an.push(hop, voices, gain.getAsDouble()));
            }
        } catch (IOException e) {
            if (!closed) {
                error = e.getMessage();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            finished = true;
            process.destroyForcibly();
        }
    }

    // trame suivante, null si la file est vide (sous-alimentation passagere ou fin)
    public List<PcmAnalyzer.Voice> poll() {
        return queue.poll();
    }

    public int buffered() {
        return queue.size();
    }

    // le decodage est fini (EOF, erreur ou close) ; il peut rester des trames dans la file
    public boolean isFinished() {
        return finished;
    }

    // fini ET plus rien a jouer
    public boolean isDrained() {
        return finished && queue.isEmpty();
    }

    // message de l'erreur de lecture, null si aucune
    public String error() {
        return error;
    }

    // attend la fin du thread de decodage (pour liberer le cache apres)
    public void join() throws InterruptedException {
        reader.join();
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        process.destroyForcibly();
        reader.interrupt();
        queue.clear();
    }
}
