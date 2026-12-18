package ovh.futiax.minecraftvideo.explain;

import ovh.futiax.minecraftvideo.Lang;

import org.bukkit.Material;

import java.util.List;

// Contenu de /vmc explain : l'etoile (une branche par commande) et, pour chaque branche, le
// graphe detaille de ses flux de donnees. Les noeuds sont places sur une grille (colonne, ligne)
// et colores selon OU le travail se fait : joueur, serveur (Java), natif (C), outil externe, client.
final class ExplainFlows {

    private ExplainFlows() {
    }

    static final char PLAYER = 'P', SERVER = 'S', NATIVE = 'N', EXTERNAL = 'X', CLIENT = 'C';

    static int sideColor(char side) {
        return switch (side) {
            case PLAYER -> 0xFFFFFF;
            case SERVER -> 0xFFD54A;
            case NATIVE -> 0xFF7A7A;
            case EXTERNAL -> 0xC9A0FF;
            default -> 0x6EE7FF; // CLIENT
        };
    }

    // Chaque texte existe en francais et en anglais ; les accesseurs suivent la langue courante.
    record Node(String id, int col, int row, char side, String titleFr, String subFr, String titleEn, String subEn) {
        String title() {
            return Lang.t(titleFr, titleEn);
        }

        String sub() {
            return Lang.t(subFr, subEn);
        }
    }

    record Edge(String from, String to, String labelFr, String labelEn) {
        String label() {
            return Lang.t(labelFr, labelEn);
        }
    }

    record Flow(String summaryFr, String summaryEn, int cols, int rows, List<Node> nodes, List<Edge> edges) {
        String summary() {
            return Lang.t(summaryFr, summaryEn);
        }
    }

    record Branch(String command, int rgb, Material bar, String textFr, String textEn, Flow flow) {
        String text() {
            return Lang.t(textFr, textEn);
        }
    }

    static Node n(String id, int col, int row, char side, String titleFr, String subFr, String titleEn, String subEn) {
        return new Node(id, col, row, side, titleFr, subFr, titleEn, subEn);
    }

    static Edge e(String from, String to, String labelFr, String labelEn) {
        return new Edge(from, to, labelFr, labelEn);
    }

    // Clic sur le centre (mcmm) : vue d'ensemble du chemin des images et du son.
    static final Flow OVERVIEW = new Flow(
            "Deux chemins vers le client : les images (mcmm → écran de cartes) et le son (ffmpeg → grains ou Simple Voice Chat).",
            "Two paths to the client: images (mcmm → map screen) and sound (ffmpeg → grains or Simple Voice Chat).",
            4, 2,
            List.of(
                    n("plugin", 0, 0, SERVER, "Plugin VMC", "Paper, Java : commandes et ticks",
                                            "VMC plugin", "Paper, Java: commands and ticks"),
                    n("mcmm", 1, 0, NATIVE, "mcmm (C)", "vidéo, photo, direct : ffmpeg → cartes",
                                            "mcmm (C)", "video, photo, live: ffmpeg → maps"),
                    n("screen", 2, 0, CLIENT, "Écran de cartes", "mur de cadres fantômes",
                                            "Map screen", "wall of ghost item frames"),
                    n("vpost", 3, 0, CLIENT, "Post effect vidéo", "palette, ou décodage du mode data",
                                            "Video post effect", "palette, or data-mode decoding"),
                    n("sound", 1, 1, SERVER, "Son", "pcm : FFT → grains du pack ; ou SVC",
                                            "Sound", "pcm: FFT → pack grains; or SVC"),
                    n("speaker", 2, 1, CLIENT, "Client", "sons vanilla ou Simple Voice Chat",
                                            "Client", "vanilla sounds or Simple Voice Chat")),
            List.of(
                    e("plugin", "mcmm", "commandes + positions (stdin)", "commands + positions (stdin)"),
                    e("mcmm", "screen", "paquets map_data", "map_data packets"),
                    e("screen", "vpost", "image", "image"),
                    e("plugin", "sound", "même source", "same source"),
                    e("sound", "speaker", "paquets de son", "sound packets")));

    static final List<Branch> BRANCHES = List.of(
            new Branch("/video", 0xFF4040, Material.RED_CONCRETE,
                    "Une URL (via yt-dlp) ou un fichier part dans mcmm : ffmpeg décode, la LUT 256³ "
                            + "convertit chaque pixel en couleur de carte, le serveur envoie des paquets "
                            + "de cartes à l'écran virtuel. Le son : grains du pack (pcm, défaut) ou Simple Voice Chat.",
                    "A URL (via yt-dlp) or a file goes into mcmm: ffmpeg decodes, the 256³ LUT turns each pixel into a map color, the server sends map packets to the virtual screen. Sound: pack grains (pcm, default) or Simple Voice Chat.",
                    new Flow("Images par mcmm et paquets de cartes, son par ffmpeg puis grains (pcm) ou Simple Voice Chat.",
                            "Images through mcmm and map packets, sound through ffmpeg then grains (pcm) or Simple Voice Chat.", 5, 3,
                            List.of(
                                    n("cmd", 0, 0, PLAYER, "/video play", "URL, fichier ou file d'attente",
                                            "/video play", "URL, file or queue"),
                                    n("ytdlp", 1, 0, EXTERNAL, "yt-dlp", "page YouTube… → vidéo ≤ 480p",
                                            "yt-dlp", "YouTube page… → video ≤ 480p"),
                                    n("cache", 2, 0, SERVER, "MediaCache", "un seul téléchargement, fichier local",
                                            "MediaCache", "one download, local file"),
                                    n("mcmm", 3, 0, NATIVE, "mcmm --daemon", "ffmpeg décode et redimensionne",
                                            "mcmm --daemon", "ffmpeg decodes and scales"),
                                    n("lut", 4, 0, NATIVE, "LUT 256³", "chaque pixel → 1 des 244 couleurs",
                                            "LUT 256³", "each pixel → 1 of 244 colors"),
                                    n("diff", 4, 1, NATIVE, "Diff + dette réseau", "seules les cartes changées partent",
                                            "Diff + network debt", "only changed maps are sent"),
                                    n("java", 3, 1, SERVER, "Plugin (Java)", "exécute les ordres de paquets",
                                            "Plugin (Java)", "runs the packet orders"),
                                    n("screen", 2, 1, CLIENT, "Écran virtuel", "mur de cadres fantômes",
                                            "Virtual screen", "wall of ghost item frames"),
                                    n("ffa", 1, 2, EXTERNAL, "ffmpeg audio", "32 kHz mono (pcm), 48 kHz (SVC)",
                                            "ffmpeg audio", "32 kHz mono (pcm), 48 kHz (SVC)"),
                                    n("pcm", 2, 2, SERVER, "Son pcm (défaut)", "FFT → grains du pack, playSound",
                                            "pcm sound (default)", "FFT → pack grains, playSound"),
                                    n("svc", 3, 2, SERVER, "Simple Voice Chat", "option : trames Opus de 20 ms",
                                            "Simple Voice Chat", "option: 20 ms Opus frames")),
                            List.of(
                                    e("cmd", "ytdlp", "URL de page", "page URL"),
                                    e("ytdlp", "cache", "mp4", "mp4"),
                                    e("cache", "mcmm", "fichier local", "local file"),
                                    e("mcmm", "lut", "images RGB", "RGB frames"),
                                    e("lut", "diff", "tuiles 128×128", "128×128 tiles"),
                                    e("diff", "java", "ordres (stdout)", "orders (stdout)"),
                                    e("java", "screen", "paquets map_data", "map_data packets"),
                                    e("cache", "ffa", "même fichier", "same file"),
                                    e("ffa", "pcm", "trames de 50 ms", "50 ms frames"),
                                    e("ffa", "svc", "PCM", "PCM"),
                                    e("pcm", "screen", "sons vanilla au centre de l'écran", "vanilla sounds at the screen center"),
                                    e("svc", "screen", "son 3D, synchro A/V", "3D sound, A/V sync")))),
            new Branch("/photo", 0xFF9A2E, Material.ORANGE_CONCRETE,
                    "Une image fixe = une lecture qui ne finit jamais : mcmm la convertit une fois, "
                            + "l'écran la garde jusqu'au /photo stop.",
                    "A still image = a playback that never ends: mcmm converts it once, the screen keeps it until /photo stop.",
                    new Flow("Une image = une lecture figée sur le même écran que /video.",
                            "An image = a frozen playback on the same screen as /video.", 5, 2,
                            List.of(
                                    n("cmd", 0, 0, PLAYER, "/photo", "image : URL ou chemin",
                                            "/photo", "image: URL or path"),
                                    n("cache", 1, 0, SERVER, "MediaCache", "télécharge l'image une fois",
                                            "MediaCache", "downloads the image once"),
                                    n("mcmm", 2, 0, NATIVE, "mcmm", "ffmpeg lit png, jpg, webp, gif",
                                            "mcmm", "ffmpeg reads png, jpg, webp, gif"),
                                    n("lut", 3, 0, NATIVE, "LUT 256³", "couleurs de carte (dither, strict)",
                                            "LUT 256³", "map colors (dither, strict)"),
                                    n("play", 3, 1, SERVER, "Lecture sans fin", "mêmes spectateurs que /video",
                                            "Endless playback", "same viewers as /video"),
                                    n("screen", 4, 0, CLIENT, "Écran virtuel", "image figée jusqu'au stop",
                                            "Virtual screen", "frozen image until stop")),
                            List.of(
                                    e("cmd", "cache", "source", "source"),
                                    e("cache", "mcmm", "fichier", "file"),
                                    e("mcmm", "lut", "image RGB", "RGB image"),
                                    e("lut", "play", "1 seule image", "a single image"),
                                    e("play", "screen", "paquets map_data", "map_data packets")))),
            new Branch("/stream", 0xFFE03A, Material.YELLOW_CONCRETE,
                    "Direct Twitch, YouTube ou HLS enregistré en tranches de fichiers, que la playlist "
                            + "enchaîne comme des vidéos (son et image restent synchrones).",
                    "A Twitch, YouTube or HLS live recorded as file slices that the playlist chains like videos (sound and image stay in sync).",
                    new Flow("Le direct devient une suite de fichiers ordinaires : pas de décalage son/image.",
                            "The live becomes a series of ordinary files: no audio/video drift.", 5, 2,
                            List.of(
                                    n("cmd", 0, 0, PLAYER, "/stream <url>", "Twitch, YouTube live, HLS",
                                            "/stream <url>", "Twitch, YouTube live, HLS"),
                                    n("ytdlp", 1, 0, EXTERNAL, "yt-dlp", "trouve l'URL du flux",
                                            "yt-dlp", "finds the stream URL"),
                                    n("rec", 2, 0, EXTERNAL, "ffmpeg", "découpe le direct en tranches",
                                            "ffmpeg", "cuts the live into slices"),
                                    n("playlist", 3, 0, SERVER, "Playlist", "joue une tranche dès la suivante",
                                            "Playlist", "plays a slice once the next starts"),
                                    n("video", 4, 0, NATIVE, "Lecture vidéo", "mcmm + ffmpeg audio, comme /video",
                                            "Video playback", "mcmm + ffmpeg audio, like /video"),
                                    n("screen", 4, 1, CLIENT, "Écran + son", "cartes + Simple Voice Chat",
                                            "Screen + sound", "maps + Simple Voice Chat"),
                                    n("delay", 2, 1, PLAYER, "/stream delay", "retard voulu",
                                            "/stream delay", "wanted delay")),
                            List.of(
                                    e("cmd", "ytdlp", "URL", "URL"),
                                    e("ytdlp", "rec", "URL du flux", "stream URL"),
                                    e("rec", "playlist", "tranche terminée", "finished slice"),
                                    e("playlist", "video", "fichier ordinaire", "ordinary file"),
                                    e("video", "screen", "images + PCM", "frames + PCM"),
                                    e("delay", "playlist", "secondes", "seconds")))),
            new Branch("/vmc", 0xE6E6E6, Material.WHITE_CONCRETE,
                    "Réglages globaux : taille d'écran, fps, audio mono/stéréo/surround, synchro A/V, "
                            + "rendu normal, dither, strict ou data.",
                    "Global settings: screen size, fps, mono/stereo/surround audio, A/V sync, normal, dither, strict or data rendering.",
                    new Flow("Les réglages sont sauvés dans config.yml et poussés au démon mcmm.",
                            "Settings are saved in config.yml and pushed to the mcmm daemon.", 5, 3,
                            List.of(
                                    n("cmd", 0, 1, PLAYER, "/vmc <réglage>", "size, fps, audio, avsync, render",
                                            "/vmc <setting>", "size, fps, audio, avsync, render"),
                                    n("cfg", 1, 1, SERVER, "config.yml", "gardé au redémarrage",
                                            "config.yml", "kept across restarts"),
                                    n("daemon", 2, 1, NATIVE, "Démon mcmm", "réglages reçus par stdin",
                                            "mcmm daemon", "settings received on stdin"),
                                    n("normal", 3, 0, NATIVE, "normal · dither · strict", "plus proche, tramage, pixel art",
                                            "normal · dither · strict", "nearest, dithering, pixel art"),
                                    n("data", 3, 2, NATIVE, "data (expérimental)", "DCT 8×8 → symboles, mur 4×2 ou 5×3",
                                            "data (experimental)", "8×8 DCT → symbols, 4×2 or 5×3 wall"),
                                    n("screen", 4, 0, CLIENT, "Écran de cartes", "image visible telle quelle",
                                            "Map screen", "image visible as is"),
                                    n("post", 4, 2, CLIENT, "Post effect vmc_data", "décode le mur en image",
                                            "Post effect vmc_data", "decodes the wall into an image")),
                            List.of(
                                    e("cmd", "cfg", "valeur", "value"),
                                    e("cfg", "daemon", "synchro", "sync"),
                                    e("daemon", "normal", "rendu image", "image render"),
                                    e("daemon", "data", "rendu data", "data render"),
                                    e("normal", "screen", "cartes", "maps"),
                                    e("data", "post", "cartes codées", "encoded maps")))),
            new Branch("/seat  /slots", 0x9AA3AD, Material.LIGHT_GRAY_CONCRETE,
                    "/seat : spectateur, caméra fixée sur l'écran (s'accroupir pour sortir). "
                            + "/slots : limite de joueurs à chaud et places réservées.",
                    "/seat: spectator, camera locked on the screen (sneak to leave). /slots: live player limit and reserved slots.",
                    new Flow("/seat fixe la caméra par paquets seuls ; /slots règle les entrées à chaud.",
                            "/seat locks the camera with packets only; /slots controls logins live.", 4, 2,
                            List.of(
                                    n("seat", 0, 0, PLAYER, "/seat [joueur]", "s'installer devant l'écran",
                                            "/seat [player]", "sit in front of the screen"),
                                    n("cam", 1, 0, SERVER, "Caméra fantôme", "text display à la distance de lecture",
                                            "Ghost camera", "text display at viewing distance"),
                                    n("setcam", 2, 0, SERVER, "Paquet set camera", "la vue du client passe dessus",
                                            "Paquet set camera", "the client view switches to it"),
                                    n("view", 3, 0, CLIENT, "Vue verrouillée", "accroupi : sortir",
                                            "Locked view", "sneak: leave"),
                                    n("slots", 0, 1, PLAYER, "/slots <n>", "limite de joueurs à chaud",
                                            "/slots <n>", "live player limit"),
                                    n("limit", 1, 1, SERVER, "Limite + réservés", "jusqu'au redémarrage",
                                            "Limit + reserved", "until restart"),
                                    n("login", 2, 1, SERVER, "Connexion", "plein ? place réservée ?",
                                            "Login", "full? reserved slot?"),
                                    n("ok", 3, 1, CLIENT, "Entrée ou refus", "les réservés passent toujours",
                                            "Join or refusal", "reserved players always get in")),
                            List.of(
                                    e("seat", "cam", "spawn (paquets)", "spawn (packets)"),
                                    e("cam", "setcam", "id de la caméra", "camera id"),
                                    e("setcam", "view", "vue fixée", "view locked"),
                                    e("slots", "limit", "nombre", "number"),
                                    e("limit", "login", "règle", "rule"),
                                    e("login", "ok", "décision", "decision")))));
}
