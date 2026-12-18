package ovh.futiax.minecraftvideo;


import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ConcurrentHashMap;

// /vmc snapshot : les octets de map REELLEMENT envoyes aux joueurs, ecran par ecran, pour verifier
// hors jeu ce que le client recoit (tools/vmc_decode.py reconstruit l'image du rendu data).
// Les deux chemins (C-Daemon et PlaybackSession Java) publient ici le dernier contenu de chaque
// tuile, par reference : aucun octet copie pendant la lecture, la copie a lieu au snapshot.
final class FrameSnapshot {

    private static final int TILE = 128;
    private static volatile int[] order = new int[0];   // index de tuile -> map id, ligne par ligne
    private static volatile int cols, rows;
    private static final ConcurrentHashMap<Integer, byte[]> latest = new ConcurrentHashMap<>();
    private static volatile long frames;               // frames publiees depuis setScreen

    private FrameSnapshot() {
    }

    static void setScreen(int[] mapIds, int width, int height) {
        latest.clear();
        order = mapIds.clone();
        cols = width;
        rows = height;
        frames = 0;
    }

    // Le daemon respawne le meme ecran pour chaque viewer : ne pas effacer les tuiles a chaque fois.
    static void setScreenIfNew(int[] mapIds, int width, int height) {
        if (!java.util.Arrays.equals(order, mapIds)) {
            setScreen(mapIds, width, height);
        }
    }

    static void tile(int mapId, byte[] pixels) {
        latest.put(mapId, pixels);
    }

    static void frameDone() {
        frames++;
    }

    // Ecrit <dir>/wall_ids.bin (cols*128 x rows*128 octets, ligne 0 = haut du mur, ids de couleur
    // de map) et <dir>/meta.txt. Rend le dossier, ou leve IOException si aucun ecran n'est connu.
    static Path write(Path baseDir, String meta) throws IOException {
        int[] ids = order;
        int c = cols, r = rows;
        if (ids.length == 0 || ids.length != c * r) {
            throw new IOException(Lang.t("aucun écran n'a encore été envoyé", "no screen has been sent yet"));
        }
        int w = c * TILE, h = r * TILE;
        byte[] wall = new byte[w * h];
        int missing = 0;
        for (int i = 0; i < ids.length; i++) {
            byte[] t = latest.get(ids[i]);
            if (t == null || t.length < TILE * TILE) {
                missing++;
                continue;
            }
            int tx = (i % c) * TILE, ty = (i / c) * TILE;
            for (int y = 0; y < TILE; y++) {
                System.arraycopy(t, y * TILE, wall, (ty + y) * w + tx, TILE);
            }
        }
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        Path dir = baseDir.resolve(stamp);
        Files.createDirectories(dir);
        Files.write(dir.resolve("wall_ids.bin"), wall);
        Files.writeString(dir.resolve("meta.txt"),
                "cols=" + c + "\nrows=" + r + "\nwidth=" + w + "\nheight=" + h
                        + "\nframes_since_start=" + frames + "\nmissing_tiles=" + missing + "\n" + meta,
                StandardCharsets.UTF_8);
        return dir;
    }
}
