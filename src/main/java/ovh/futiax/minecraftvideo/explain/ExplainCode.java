package ovh.futiax.minecraftvideo.explain;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Clic sur un bloc d'un graphe de /vmc explain : extrait du code qui fait ce travail.
// Les sources lues sont embarquees dans le jar sous explain-src/ (voir pom.xml) : java/... pour le
// plugin, natives/ pour mcmm et le demon C, shaders/ pour le pack.
// Une reference = fichier + ancre (debut d'une ligne, espaces ignores) ; l'extrait commence a la
// premiere ligne qui contient l'ancre.
final class ExplainCode {

    private ExplainCode() {
    }

    record Ref(String path, String anchor) {
        String fileName() {
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    record Snippet(Ref ref, int firstLine, List<String> lines) {}

    static final int MAX_LINES = 18;
    static final int MAX_COLS = 92;

    private static final String J = "java/ovh/futiax/";
    private static final String V = J + "minecraftvideo/";
    private static final String DAEMON = "natives/vmc_daemon.h", MCMM = "natives/mcmm.c";
    private static final String POST = "shaders/post/", TEXT_VSH = "shaders/core/text.vsh",
            TEXT_FSH = "shaders/core/text.fsh";

    // cle : "<commande de la branche>/<id du noeud>", "mcmm/<id>" pour la vue d'ensemble
    private static final Map<String, Ref> REFS = new HashMap<>();

    private static void ref(String flow, String node, String path, String anchor) {
        REFS.put(flow + "/" + node, new Ref(path, anchor));
    }

    static {
        String f = "mcmm";
        ref(f, "plugin", V + "MinecraftVideoPlugin.java", "public void onEnable()");
        ref(f, "mcmm", MCMM, "static int stream_video(");
        ref(f, "screen", V + "VirtualScreen.java", "public void sendFrame(");
        ref(f, "vpost", POST + "custom_palette.fsh", "void main()");
        ref(f, "sound", V + "PlaybackSession.java", "private SessionAudio attachPcm(");
        ref(f, "speaker", V + "PcmPlayback.java", "private void play(");

        f = "/video";
        ref(f, "cmd", V + "VideoCommand.java", "private void handlePlay(");
        ref(f, "ytdlp", V + "YtDlpResolver.java", "public Path download(");
        ref(f, "cache", V + "MediaCache.java", "public String acquire(");
        ref(f, "mcmm", DAEMON, "static void dm_cmd_video_play(");
        ref(f, "lut", MCMM, "static void build_full_lut(");
        ref(f, "diff", DAEMON, "static void dm_tick_frame(");
        ref(f, "java", V + "McmmDaemon.java", "private void handleDaemonInstruction(");
        ref(f, "screen", V + "VirtualScreen.java", "private void sendSpawnAndMetadata(");
        ref(f, "ffa", V + "AudioStream.java", "public AudioStream(");
        ref(f, "pcm", V + "pcm/PcmAnalyzer.java", "List<Voice> push(");
        ref(f, "svc", V + "AudioPlayback.java", "private short[] supplyFrame(");

        f = "/photo";
        ref(f, "cmd", V + "PhotoCommand.java", "public boolean onCommand(");
        ref(f, "cache", V + "MediaCache.java", "public String acquire(");
        ref(f, "mcmm", V + "StillClip.java", "static Path build(");
        ref(f, "lut", MCMM, "static int convert_frame_dithered(");
        ref(f, "play", V + "PlaybackSession.java", "public static PlaybackSession photo(");
        ref(f, "screen", V + "PlaybackSession.java", "private void freezeFirstFrame(");

        f = "/stream";
        ref(f, "cmd", V + "StreamCommand.java", "private void start(");
        ref(f, "ytdlp", V + "YtDlpResolver.java", "public String resolveLive(");
        ref(f, "rec", V + "LiveStream.java", "public void start(");
        ref(f, "playlist", V + "LiveStream.java", "private void startPlaybackIfIdle(");
        ref(f, "video", V + "PlaybackSession.java", "private String awaitLiveContinuation(");
        ref(f, "screen", V + "PlaybackSession.java", "private AudioPlayback attachAudio(");
        ref(f, "delay", V + "StreamCommand.java", "private boolean delay(");

        f = "/vmc";
        ref(f, "cmd", V + "VmcCommand.java", "public boolean onCommand(");
        ref(f, "cfg", V + "VmcCommand.java", "private void handleSize(");
        ref(f, "daemon", DAEMON, "static void dm_handle_vmc_cmd(");
        ref(f, "normal", MCMM, "static int convert_frame_dithered(");
        ref(f, "data", MCMM, "static void data_frame_to_ids(");
        ref(f, "screen", V + "VirtualScreen.java", "public void sendFrame(");
        ref(f, "post", POST + "vmc_data_draw.fsh", "void main()");

        f = "/seat  /slots";
        ref(f, "seat", V + "SeatCommand.java", "public boolean onCommand(");
        ref(f, "cam", V + "ScreenCamera.java", "static void setScreen(");
        ref(f, "setcam", V + "ScreenCamera.java", "private static void attach(");
        ref(f, "view", V + "ScreenCamera.java", "public void onSneak(");
        ref(f, "slots", V + "SlotsCommand.java", "public boolean onCommand(");
        ref(f, "limit", V + "SlotsCommand.java", "Bukkit.setMaxPlayers(n);");
        ref(f, "login", V + "SlotsCommand.java", "public void onFullCheck(");
        ref(f, "ok", V + "SlotsCommand.java", "private List<String> reserved()");
    }

    static Ref find(String flowKey, String nodeId) {
        return REFS.get(flowKey + "/" + nodeId);
    }

    static Iterable<Ref> all() {
        return REFS.values();
    }

    private static final Map<String, List<String>> FILES = new ConcurrentHashMap<>();

    // null si le fichier ou l'ancre est introuvable
    static Snippet load(org.bukkit.plugin.java.JavaPlugin plugin, Ref ref) {
        List<String> file = FILES.computeIfAbsent(ref.path(), p -> read(plugin, p));
        if (file.isEmpty()) {
            return null;
        }
        int start = -1;
        for (int i = 0; i < file.size(); i++) {
            if (file.get(i).contains(ref.anchor())) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            return null;
        }
        // remonte sur le commentaire juste au-dessus (2 lignes au plus)
        int from = start;
        while (from > 0 && start - from < 2 && isComment(file.get(from - 1))) {
            from--;
        }
        int to = Math.min(file.size(), from + MAX_LINES);
        List<String> lines = new ArrayList<>(file.subList(from, to));
        // indentation commune retiree
        int indent = Integer.MAX_VALUE;
        for (String l : lines) {
            if (!l.isBlank()) {
                indent = Math.min(indent, l.length() - l.stripLeading().length());
            }
        }
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i).replace("\t", "    ");
            l = l.length() >= indent ? l.substring(Math.min(indent, l.length())) : l.strip();
            if (l.length() > MAX_COLS) {
                l = l.substring(0, MAX_COLS - 1) + "…";
            }
            lines.set(i, l);
        }
        return new Snippet(ref, from + 1, lines);
    }

    private static boolean isComment(String l) {
        String s = l.strip();
        return s.startsWith("//") || s.startsWith("/*") || s.startsWith("*");
    }

    private static List<String> read(org.bukkit.plugin.java.JavaPlugin plugin, String path) {
        try (InputStream in = plugin.getResource("explain-src/" + path)) {
            if (in == null) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) {
                    out.add(l);
                }
            }
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    // ---------------------------------------------------------------- coloration

    private static final TextColor C_TEXT = TextColor.color(0xD4D4D4), C_NUM_LINE = TextColor.color(0x6E7681),
            C_COMMENT = TextColor.color(0x6A9955), C_STRING = TextColor.color(0xCE9178),
            C_KEYWORD = TextColor.color(0x569CD6), C_NUMBER = TextColor.color(0xB5CEA8),
            C_TYPE = TextColor.color(0x4EC9B0);

    private static final Set<String> KEYWORDS = Set.of(
            "public", "private", "protected", "static", "final", "void", "int", "long", "double", "float",
            "boolean", "byte", "short", "char", "if", "else", "for", "while", "do", "return", "new", "switch",
            "case", "default", "break", "continue", "try", "catch", "finally", "throw", "throws", "synchronized",
            "this", "null", "true", "false", "record", "var", "class", "import", "instanceof",
            // C / GLSL
            "const", "unsigned", "struct", "uint8_t", "uint16_t", "uint32_t", "uint64_t", "int16_t", "int32_t",
            "int64_t", "size_t", "inline", "sizeof", "uniform", "in", "out", "layout", "vec2", "vec3", "vec4",
            "ivec2", "ivec3", "ivec4", "mat4", "sampler2D", "bool", "uint", "flat", "discard");

    static Component render(Snippet s) {
        TextComponent.Builder b = Component.text();
        b.append(Component.text(s.ref().path(), NamedTextColor.YELLOW, TextDecoration.BOLD))
                .append(Component.text(" : " + s.firstLine(), NamedTextColor.GOLD));
        int width = String.valueOf(s.firstLine() + s.lines().size()).length();
        boolean inBlock = false;
        for (int i = 0; i < s.lines().size(); i++) {
            String num = String.valueOf(s.firstLine() + i);
            b.appendNewline().append(Component.text(" ".repeat(width - num.length()) + num + "  ", C_NUM_LINE));
            String line = s.lines().get(i);
            String st = line.strip();
            if (inBlock || st.startsWith("/*") || st.startsWith("*") || st.startsWith("//")) {
                b.append(Component.text(line, C_COMMENT));
                if (st.startsWith("/*")) {
                    inBlock = true;
                }
                if (line.contains("*/")) {
                    inBlock = false;
                }
                continue;
            }
            colorLine(b, line);
        }
        return b.build();
    }

    private static void colorLine(TextComponent.Builder b, String line) {
        int i = 0, n = line.length();
        StringBuilder plain = new StringBuilder();
        while (i < n) {
            char c = line.charAt(i);
            if (c == '/' && i + 1 < n && line.charAt(i + 1) == '/') {
                flush(b, plain);
                b.append(Component.text(line.substring(i), C_COMMENT));
                return;
            }
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < n && line.charAt(j) != c) {
                    j += line.charAt(j) == '\\' ? 2 : 1;
                }
                j = Math.min(n, j + 1);
                flush(b, plain);
                b.append(Component.text(line.substring(i, j), C_STRING));
                i = j;
                continue;
            }
            if (Character.isJavaIdentifierStart(c)) {
                int j = i;
                while (j < n && Character.isJavaIdentifierPart(line.charAt(j))) {
                    j++;
                }
                String w = line.substring(i, j);
                TextColor col = KEYWORDS.contains(w) ? C_KEYWORD
                        : Character.isUpperCase(w.charAt(0)) && w.length() > 1 && !w.equals(w.toUpperCase())
                        ? C_TYPE : null;
                if (col != null) {
                    flush(b, plain);
                    b.append(Component.text(w, col));
                } else {
                    plain.append(w);
                }
                i = j;
                continue;
            }
            if (Character.isDigit(c)) {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(line.charAt(j)) || line.charAt(j) == '.')) {
                    j++;
                }
                flush(b, plain);
                b.append(Component.text(line.substring(i, j), C_NUMBER));
                i = j;
                continue;
            }
            plain.append(c);
            i++;
        }
        flush(b, plain);
    }

    private static void flush(TextComponent.Builder b, StringBuilder plain) {
        if (!plain.isEmpty()) {
            b.append(Component.text(plain.toString(), C_TEXT));
            plain.setLength(0);
        }
    }
}
