package ovh.futiax.minecraftvideo;


import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// Reglages GLOBAUX du plugin, persistes dans config.yml et lus au demarrage de la lecture
// suivante. Ils vivaient sous /video option : des reglages de serveur sous la commande qui
// pilote UNE video, c'etait bizarre.
// /vmc                                       affiche les reglages
// /vmc size <width> <height>                 taille d'ecran par defaut (maps)
// /vmc fps <n>                               fps par defaut, separes de la taille : en rendu data
//                                            la taille est imposee par le mur, seuls les fps se reglent
// /vmc sound <pcm|svc>                       moteur du son : pcm (sans mod, defaut) ou Simple Voice Chat
// /vmc audio <mono|stereo|surround>          mode audio (svc seulement)
// /vmc avsync <ms>                           delai de sync A/V du moteur actif
// /vmc render <normal|dither|strict|data>    rendu des couleurs ("dither" = ancien nom)
// /vmc data <wan|lan>                        mur du rendu data (4x2 ou 5x3 maps)
// /vmc qmin <0-255>                          plancher du pas de quantification du rendu data
// /vmc snapshot [n] [ticks]                  ecrit les octets de map envoyes (plugins/VMC/snapshots)
// /vmc hwaccel <none|vaapi>                   decodage video GPU dans ffmpeg (config ffmpeg-hwaccel)
// /vmc omp <default|passive|active>           attente des threads OpenMP de mcmm (config omp-wait-policy)
// /vmc sub <size|height|depth> <valeur>      geometrie de l'overlay sous-titres
// /vmc debug <on|off>                        temps de chaque etape dans un CSV, jusqu'au redemarrage
// /vmc explain [off]                         schema des commandes et de leurs flux, devant le joueur
// /vmc lang <en|fr>                          langue des messages
public final class VmcCommand implements CommandExecutor, TabCompleter {

    private static final List<String> KEYWORDS = List.of("audio", "avsync", "daemon", "data", "debug", "explain", "fps", "hwaccel", "lang", "omp", "patches", "qmin", "render", "skip", "settings-info", "size", "snapshot", "sound", "sub");

    private final MinecraftVideoPlugin plugin;

    public VmcCommand(MinecraftVideoPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String key = args.length >= 1 ? args[0].toLowerCase(Locale.ROOT) : "";
        switch (key) {
            case "settings-info", "info" -> handleSettingsInfo(sender);
            case "daemon" -> handleDaemon(sender, label, args);
            case "sound", "backend" -> handleSound(sender, label, args);
            case "audio" -> handleAudio(sender, label, args);
            case "avsync" -> handleAvsync(sender, label, args);
            case "render", "dither" -> handleRender(sender, label, args);
            case "data" -> handleData(sender, label, args);
            case "qmin" -> handleQmin(sender, label, args);
            case "skip" -> handleSkip(sender, label, args);
            case "patches" -> {
                if (args.length >= 2 && (args[1].equalsIgnoreCase("on") || args[1].equalsIgnoreCase("off"))) {
                    plugin.getConfig().set("map-patches", args[1].equalsIgnoreCase("on"));
                    plugin.saveConfig();
                }
                sender.sendMessage(Lang.t("[MinecraftVideo] Patchs partiels des cartes : ", "[MinecraftVideo] Partial map patches: ")
                        + (plugin.getConfig().getBoolean("map-patches", true) ? "on" : "off")
                        + Lang.t(". Daemon : dès la prochaine image ; lecture Java : au prochain /video play.", ". Daemon: from the next frame; Java playback: at the next /video play."));
            }
            case "snapshot" -> handleSnapshot(sender, args);
            case "hwaccel" -> handleHwaccel(sender, label, args);
            case "omp" -> handleOmp(sender, label, args);
            case "sub", "subs", "subtitle" -> handleSub(sender, label, args);
            case "size" -> handleSize(sender, label, args);
            case "fps" -> handleFps(sender, label, args);
            case "debug" -> handleDebug(sender, label, args);
            case "lang", "language" -> handleLang(sender, label, args);
            case "explain" -> {
                if (!(sender instanceof org.bukkit.entity.Player player)) {
                    sender.sendMessage(Lang.t("[MinecraftVideo] /" + label + " explain s'affiche devant un joueur : lance-le en jeu.",
                            "[MinecraftVideo] /" + label + " explain is shown in front of a player: run it in game."));
                } else if (args.length >= 2 && args[1].equalsIgnoreCase("off")) {
                    plugin.getExplainGraph().hide(player);
                } else {
                    plugin.getExplainGraph().toggle(player);
                }
                return true;
            }
            default -> showSettings(sender, label);
        }
        if (plugin.isDaemonMode() && plugin.getDaemon() != null && plugin.getDaemon().isRunning()) {
            plugin.getDaemon().syncConfigToDaemon();
        }
        return true;
    }

    // en rendu data la taille sauvegardee n'est pas celle de l'ecran : on le dit
    private String dataSizeNote() {
        RenderMode.DataWall wall = RenderMode.DataWall.fromConfig(plugin.getConfig());
        return RenderMode.fromConfig(plugin.getConfig()) == RenderMode.DATA
                ? Lang.t(" (rendu data : l'écran est toujours le mur ", " (data rendering: the screen is always the ") + wall.configName() + ", "
                        + wall.width() + "x" + wall.height() + Lang.t(" cartes)", " maps wall)")
                : "";
    }

    // /vmc : affiche tout
    // /vmc lang <en|fr> : langue des messages, enregistree dans config.yml
    private void handleLang(CommandSender sender, String label, String[] args) {
        if (args.length < 2 || !(args[1].equalsIgnoreCase("en") || args[1].equalsIgnoreCase("fr"))) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Langue : ", "[MinecraftVideo] Language: ") + Lang.code()
                    + Lang.t(". Pour changer : /", ". To change: /") + label + " lang <en|fr>");
            return;
        }
        plugin.getConfig().set("language", args[1].toLowerCase(Locale.ROOT));
        plugin.saveConfig();
        Lang.load(plugin.getConfig());
        sender.sendMessage(Lang.t("[MinecraftVideo] Langue réglée sur le français (enregistré dans config.yml).",
                "[MinecraftVideo] Language set to English (saved in config.yml)."));
    }

    private void showSettings(CommandSender sender, String label) {
        sender.sendMessage(Lang.t("[MinecraftVideo] Réglages : ", "[MinecraftVideo] Settings: ")
                + plugin.getConfig().getInt("default-width", 4) + "x"
                + plugin.getConfig().getInt("default-height", 3) + Lang.t(" cartes @ ", " maps @ ")
                + plugin.getConfig().getInt("default-fps", 10) + " fps, " + Lang.t("son ", "sound ")
                + plugin.buildAudioSettings().describe()
                + ", avsync " + plugin.buildAudioSettings().audioSkipMillis() + Lang.t(" ms, rendu ", " ms, render ")
                + RenderMode.fromConfig(plugin.getConfig()).configName() + dataSizeNote());
        sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + Lang.t(" size <largeur> <hauteur>", " size <width> <height>"));
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " fps <1-" + VideoCommand.MAX_FPS + ">");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " sound <pcm|svc>");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " audio <mono|stereo|surround>" + Lang.t(" (svc)", " (svc)"));
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " avsync <ms>");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + Lang.t(" explain (schéma des commandes), lang <en|fr>", " explain (command diagram), lang <en|fr>"));
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " render <normal|dither|strict|data>");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " data <wan|lan>");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " sub <size|height|depth> <valeur>");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " debug <on|off>");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " daemon <on|off>");
        sender.sendMessage(Lang.t("          ou : /", "          or: /") + label + " settings-info");
    }

    // /vmc settings-info : affiche l'etat detaille de tous les reglages actifs
    private void handleSettingsInfo(CommandSender sender) {
        var cfg = plugin.getConfig();
        RenderMode render = RenderMode.fromConfig(cfg);
        RenderMode.DataWall wall = RenderMode.DataWall.fromConfig(cfg);
        int defW = cfg.getInt("default-width", 4);
        int defH = cfg.getInt("default-height", 3);
        int effW = render == RenderMode.DATA ? wall.width() : defW;
        int effH = render == RenderMode.DATA ? wall.height() : defH;
        int fps = cfg.getInt("default-fps", 10);
        boolean daemonOn = plugin.isDaemonMode();
        boolean daemonAlive = plugin.getDaemon() != null && plugin.getDaemon().isRunning();
        boolean debugOn = plugin.isDebugTimings();
        boolean audioEnabled = cfg.getBoolean("audio-enabled", true);
        AudioSettings audioSettings = plugin.buildAudioSettings();
        long avsync = audioSettings.audioSkipMillis();
        int startDelay = cfg.getInt("audio-start-delay-ms", 1000);
        double subSize = cfg.getDouble("subtitle-size", 1.0);
        double subHeight = cfg.getDouble("subtitle-height", 0.45);
        double subDepth = cfg.getDouble("subtitle-depth", 0.05);
        int viewerRange = cfg.getInt("viewer-range-blocks", 64);
        boolean controlBar = cfg.getBoolean("control-bar-enabled", true);
        String postEffect = cfg.getString("post-effect", "");
        String activeEffect = plugin.getPostEffects().effectFor(render, wall);

        sender.sendMessage(Lang.t("§b=== [MinecraftVideo] Détail des réglages ===", "§b=== [MinecraftVideo] Settings detail ==="));
        sender.sendMessage("  §7Daemon C      : §f" + (daemonOn ? "ON" + (daemonAlive ? Lang.t(" (en marche)", " (running)") : Lang.t(" (en attente)", " (waiting)")) : "OFF"));
        sender.sendMessage(Lang.t("  §7CSV de debug  : §f", "  §7Debug CSV     : §f") + (debugOn ? "ON (" + plugin.getDataFolder().toPath().resolve("debug") + ")" : "OFF"));
        sender.sendMessage(Lang.t("  §7Mode de rendu : §f", "  §7Render mode   : §f") + render.configName()
                + (render == RenderMode.DATA ? Lang.t(" (mur : ", " (wall: ") + wall.configName() + " " + wall.width() + "x" + wall.height() + ")" : ""));
        sender.sendMessage(Lang.t("  §7Taille écran  : §f", "  §7Screen size   : §f") + effW + "x" + effH + Lang.t(" cartes", " maps")
                + (render == RenderMode.DATA ? Lang.t(" (imposée par le mur data ; défaut de la config : ", " (set by the data wall; config default: ") + defW + "x" + defH + ")" : ""));
        sender.sendMessage(Lang.t("  §7Images/s      : §f", "  §7Frames/s      : §f") + fps + Lang.t(" fps (budget ", " fps (budget ") + (1000.0 / fps) + Lang.t(" ms/image)", " ms/frame)"));
        sender.sendMessage("  §7Post-effect   : §f" + (activeEffect.isEmpty() ? "none" : activeEffect)
                + (postEffect != null && !postEffect.isBlank() ? Lang.t(" (configuré : ", " (configured: ") + postEffect + ")" : ""));
        sender.sendMessage(Lang.t("  §7Portée        : §f", "  §7Range         : §f") + (viewerRange <= 0 ? Lang.t("illimitée", "unlimited") : viewerRange + Lang.t(" blocs", " blocks"))
                + Lang.t(" | Barre de contrôle : ", " | Control bar: ") + (controlBar && render != RenderMode.DATA ? "ON" : "OFF"));
        sender.sendMessage("  §7Audio         : §f" + (audioEnabled ? audioSettings.describe()
                + (audioSettings.backend() == AudioBackend.PCM ? " (" + audioSettings.pcmVoices() + Lang.t(" voix, gain ", " voices, gain ") + audioSettings.pcmGain() + ")" : "")
                : "disabled")
                + " (avsync : " + avsync + Lang.t(" ms, délai de départ : ", " ms, start delay: ") + startDelay + " ms)");
        sender.sendMessage(Lang.t("  §7Sous-titres   : §ftaille=", "  §7Subtitles     : §fsize=") + subSize + Lang.t(", hauteur=", ", height=") + subHeight + Lang.t(", profondeur=", ", depth=") + subDepth);
    }

    // /vmc daemon [on|off] : active ou desactive le mode ou le demon C gere toute la session
    private void handleDaemon(CommandSender sender, String label, String[] args) {
        String value = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "";
        if (!value.equals("on") && !value.equals("off")) {
            sender.sendMessage("[MinecraftVideo] Mode daemon C : "
                    + (plugin.isDaemonMode() ? "ON" : "OFF")
                    + Lang.t(". Pour changer : /", ". To change: /") + label + " daemon <on|off>");
            return;
        }
        boolean on = value.equals("on");
        plugin.getConfig().set("c-daemon", on);
        plugin.saveConfig();
        plugin.setDaemonMode(on);
        sender.sendMessage(on
                ? Lang.t("[MinecraftVideo] Mode daemon C activé (mcmm --daemon gère l'écran, le rythme, le diff et les déplacements).", "[MinecraftVideo] C daemon mode on (mcmm --daemon handles the screen, pacing, diff and seeking).")
                : Lang.t("[MinecraftVideo] Mode daemon C désactivé (retour à la lecture Java).", "[MinecraftVideo] C daemon mode off (back to Java playback)."));
    }

    // /vmc debug [on|off] : pas persiste, et pas de fichier tant qu'aucune frame n'est mesuree
    private void handleDebug(CommandSender sender, String label, String[] args) {
        String value = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "";
        if (!value.equals("on") && !value.equals("off")) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Mesures de debug : ", "[MinecraftVideo] Debug timings: ")
                    + (plugin.isDebugTimings() ? "on" : "off") + Lang.t(". Pour changer : /", ". To change: /") + label + " debug <on|off>");
            return;
        }
        boolean on = value.equals("on");
        plugin.setDebugTimings(on);
        sender.sendMessage(on
                ? Lang.t("[MinecraftVideo] Mesures de debug activées jusqu'au prochain redémarrage : un CSV par vidéo, dès maintenant, dans ", "[MinecraftVideo] Debug timings on until the next restart: one CSV per video, starting now, in ")
                        + plugin.getDataFolder().toPath().resolve("debug") + "."
                : Lang.t("[MinecraftVideo] Mesures de debug désactivées.", "[MinecraftVideo] Debug timings off."));
    }

    // /vmc size [<width> <height>] : affiche ou regle/persiste la taille d'ecran par defaut
    private void handleSize(CommandSender sender, String label, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Taille d'écran par défaut : ", "[MinecraftVideo] Default screen size: ")
                    + plugin.getConfig().getInt("default-width", 4) + "x"
                    + plugin.getConfig().getInt("default-height", 3) + Lang.t(" cartes", " maps") + dataSizeNote() + ".");
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + Lang.t(" size <largeur> <hauteur>", " size <width> <height>"));
            return;
        }
        int width;
        int height;
        try {
            width = Integer.parseInt(args[1]);
            height = Integer.parseInt(args[2]);
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("<largeur> et <hauteur> doivent être des nombres entiers.", "<width> and <height> must be whole numbers."));
            return;
        }
        if (width < 1 || width > VideoCommand.MAX_DIMENSION
                || height < 1 || height > VideoCommand.MAX_DIMENSION) {
            sender.sendMessage(Lang.t("La taille de l'écran doit être entre 1x1 et ", "The screen size must be between 1x1 and ")
                    + VideoCommand.MAX_DIMENSION + "x" + VideoCommand.MAX_DIMENSION + Lang.t(" cartes.", " maps."));
            return;
        }
        plugin.getConfig().set("default-width", width);
        plugin.getConfig().set("default-height", height);
        plugin.saveConfig();
        sender.sendMessage(Lang.t("[MinecraftVideo] Taille d'écran par défaut enregistrée : ", "[MinecraftVideo] Default screen size saved: ") + width + "x" + height
                + Lang.t(" cartes", " maps") + dataSizeNote() + Lang.t(". S'applique au prochain /video play, /photo ou /stream.", ". Applies to the next /video play, /photo or /stream."));
    }

    // /vmc fps [n] : affiche ou regle/persiste les fps par defaut
    private void handleFps(CommandSender sender, String label, String[] args) {
        int cur = plugin.getConfig().getInt("default-fps", 10);
        if (args.length < 2) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Images par seconde par défaut : ", "[MinecraftVideo] Default frames per second: ") + cur + " fps.");
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " fps <1-" + VideoCommand.MAX_FPS + ">");
            return;
        }
        int fps;
        try {
            fps = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("<fps> doit être un nombre entier.", "<fps> must be a whole number."));
            return;
        }
        if (fps < 1 || fps > VideoCommand.MAX_FPS) {
            sender.sendMessage(Lang.t("Les fps doivent être entre 1 et ", "fps must be between 1 and ") + VideoCommand.MAX_FPS + ".");
            return;
        }
        plugin.getConfig().set("default-fps", fps);
        plugin.saveConfig();
        sender.sendMessage(Lang.t("[MinecraftVideo] Images par seconde par défaut enregistrées : ", "[MinecraftVideo] Default frames per second saved: ") + fps + " fps (avant : " + cur
                + Lang.t("). Le débit et la charge du serveur suivent. S'applique au prochain /video play ou /stream.", "). Bandwidth and server load follow. Applies to the next /video play or /stream."));
    }

    // /vmc sound [pcm|svc] : affiche ou regle/persiste le moteur du son des videos et directs
    private void handleSound(CommandSender sender, String label, String[] args) {
        AudioBackend cur = AudioBackend.fromConfig(plugin.getConfig().getString("audio-backend", "pcm"));
        if (args.length < 2) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Moteur du son : ", "[MinecraftVideo] Sound engine: ") + cur.configName());
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " sound <pcm|svc>"
                    + Lang.t(" (pcm = sans mod, svc = Simple Voice Chat).", " (pcm = no mod, svc = Simple Voice Chat)."));
            return;
        }
        String name = args[1].toLowerCase(Locale.ROOT);
        if (!AudioBackend.configNames().contains(name)) {
            sender.sendMessage(Lang.t("Le moteur du son doit être 'pcm' ou 'svc'.", "The sound engine must be 'pcm' or 'svc'."));
            return;
        }
        plugin.getConfig().set("audio-backend", name);
        plugin.saveConfig();
        String detail = AudioBackend.fromConfig(name) == AudioBackend.PCM
                ? Lang.t(" : sans mod, le son passe par des paquets de son vanilla et le resource pack (mono, son « vocodeur »).",
                        ": no mod, the sound goes through vanilla sound packets and the resource pack (mono, \"vocoder\" sound).")
                : Lang.t(" : Simple Voice Chat, le mod doit être sur le serveur et chez chaque joueur.",
                        ": Simple Voice Chat, the mod must be on the server and on every player's client.")
                        + (plugin.getVoicechatHook() == null ? Lang.t(" ATTENTION : Simple Voice Chat n'est pas installé, les vidéos seront muettes.",
                                " WARNING: Simple Voice Chat is not installed, videos will be silent.") : "");
        sender.sendMessage(Lang.t("[MinecraftVideo] Moteur du son enregistré : ", "[MinecraftVideo] Sound engine saved: ") + name + detail
                + Lang.t(" S'applique au prochain /video play ou /stream.", " Applies to the next /video play or /stream."));
    }

    // /vmc audio [mono|stereo|surround] : affiche ou regle/persiste le mode audio
    private void handleAudio(CommandSender sender, String label, String[] args) {
        String cur = AudioMode.fromConfig(
                plugin.getConfig().getString("audio-mode", "mono")).configName();
        if (args.length < 2) {
            sender.sendMessage("[MinecraftVideo] Mode audio actuel : " + cur);
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " audio <mono|stereo|surround>");
            return;
        }
        String mode = args[1].toLowerCase(Locale.ROOT);
        if (!AudioMode.configNames().contains(mode)) {
            sender.sendMessage(Lang.t("Le mode audio doit être 'mono', 'stereo' ou 'surround'.", "The audio mode must be 'mono', 'stereo' or 'surround'."));
            return;
        }
        plugin.getConfig().set("audio-mode", mode);
        plugin.saveConfig();
        String detail = switch (AudioMode.fromConfig(mode)) {
            case MONO -> Lang.t(" : un seul canal, au centre de l'écran.", ": a single channel, at the center of the screen.");
            case STEREO -> Lang.t(" : gauche et droite placées aux bords de l'écran.", ": left and right placed at the edges of the screen.");
            case SURROUND -> Lang.t(" : 6 enceintes : avant gauche, centre et droite à l'écran,", ": 6 speakers: front left, center and right on the screen,")
                    + Lang.t(" un caisson à sa base, les arrière derrière le public.", " a subwoofer at its base, the rears behind the audience.");
        };
        sender.sendMessage(Lang.t("[MinecraftVideo] Mode audio enregistré : ", "[MinecraftVideo] Audio mode saved: ") + mode + detail
                + Lang.t(" S'applique au prochain /video play.", " Applies to the next /video play.")
                + (AudioBackend.fromConfig(plugin.getConfig().getString("audio-backend", "pcm")) == AudioBackend.PCM
                        ? Lang.t(" Ne sert qu'avec /vmc sound svc (le son pcm est mono).", " Only used with /vmc sound svc (pcm sound is mono).") : ""));
    }

    // /vmc render [normal|dither|strict|data] : affiche ou regle/persiste le rendu des couleurs
    // (RenderMode). "dither" reste accepte comme nom du reglage, avec son on/off d'avant :
    // c'etait un booleen, le switch a positions l'a remplace.
    private void handleRender(CommandSender sender, String label, String[] args) {
        RenderMode cur = RenderMode.fromConfig(plugin.getConfig());
        RenderMode.DataWall wall = RenderMode.DataWall.fromConfig(plugin.getConfig());
        if (args.length < 2) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Mode de rendu : ", "[MinecraftVideo] Render mode: ") + cur.configName() + ".");
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " render <normal|dither|strict|data>");
            sender.sendMessage(Lang.t("  normal : adapté à l'écran ; dither : dégradés plus doux,", "  normal: fitted to the screen; dither: smoother gradients,")
                    + Lang.t(" plus de débit ; strict : exact au pixel (échelle entière, sans mélange),", " more bandwidth; strict: pixel exact (integer scale, no blending),")
                    + Lang.t(" pour le pixel art et les QR codes ; data : expérimental, un mur de ", " for pixel art and QR codes; data: experimental, a wall of ")
                    + wall.width() + "x" + wall.height()
                    + Lang.t(" cartes que seul le resource pack VMC décode (taille : /", " maps that only the VMC resource pack decodes (size: /") + label + " data).");
            return;
        }
        RenderMode mode = switch (args[1].toLowerCase(Locale.ROOT)) {
            case "on", "true" -> RenderMode.DITHER;
            case "off", "false" -> RenderMode.NORMAL;
            default -> RenderMode.parse(args[1]);
        };
        if (mode == null) {
            sender.sendMessage(Lang.t("Le mode de rendu doit être 'normal', 'dither', 'strict' ou 'data'.", "The render mode must be 'normal', 'dither', 'strict' or 'data'."));
            return;
        }
        plugin.getConfig().set("render-mode", mode.configName());
        plugin.getConfig().set("dither", null);     // l'ancien booleen ne doit plus rien dire
        plugin.saveConfig();
        String detail = switch (mode) {
            case NORMAL -> ".";
            case DITHER -> Lang.t(" : dégradés plus doux ; surveille les images perdues avec /video status.", ": smoother gradients; watch for lost frames with /video status.");
            case STRICT -> Lang.t(" : chaque pixel de carte est un pixel de la source : échelle entière, centré", ": each map pixel is a source pixel: integer scale, centered")
                    + Lang.t(" sur fond noir. Choisis une taille d'écran qui divise l'image exactement.", " on black. Pick a screen size that divides the image exactly.");
            case DATA -> Lang.t(" : EXPÉRIMENTAL : l'image est compressée dans un mur de ", ": EXPERIMENTAL: the image is compressed into a wall of ")
                    + wall.width() + "x" + wall.height() + Lang.t(" cartes de symboles", " maps of colored")
                    + Lang.t(" colorés (toujours cette taille, /", " symbols (always this size, /") + label + Lang.t(" data pour la changer) que seuls", " data to change it) that only")
                    + Lang.t(" les joueurs avec le resource pack VMC (", " players with the VMC resource pack (") + wall.effect() + Lang.t(") peuvent décoder ;", ") can decode;")
                    + Lang.t(" les autres voient du bruit.", " others see noise.");
        };
        sender.sendMessage(Lang.t("[MinecraftVideo] Mode de rendu enregistré : ", "[MinecraftVideo] Render mode saved: ") + mode.configName() + detail
                + Lang.t(" S'applique au prochain /video play, /photo ou /stream.", " Applies to the next /video play, /photo or /stream."));
    }

    // /vmc data [wan|lan] : affiche ou regle/persiste le mur du rendu data (RenderMode.DataWall).
    // lan = plus de donnees donc une meilleure image, mais deux fois le debit du wan, et un mur
    // qui ne se lit en 1080p que d'une plage etroite (2,1 a 3,1 blocs en FOV 70)
    private void handleData(CommandSender sender, String label, String[] args) {
        RenderMode.DataWall cur = RenderMode.DataWall.fromConfig(plugin.getConfig());
        if (args.length < 2) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Mur data : ", "[MinecraftVideo] Data wall: ") + cur.configName() + " ("
                    + cur.width() + "x" + cur.height() + Lang.t(" cartes).", " maps)."));
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " data <wan|lan>");
            sender.sendMessage(Lang.t("  wan : 4x2 cartes, image 848x464, jusqu'à ~9 Mbit/s par spectateur à", "  wan: 4x2 maps, 848x464 image, up to ~9 Mbit/s per viewer at")
                    + Lang.t(" 10 fps ; lan : 5x3 cartes, image 1232x720, jusqu'à ~19 Mbit/s à 10 fps.", " 10 fps; lan: 5x3 maps, 1232x720 image, up to ~19 Mbit/s at 10 fps.")
                    + Lang.t(" Utilisé seulement avec /", " Only used with /") + label + " render data.");
            return;
        }
        RenderMode.DataWall wall = RenderMode.DataWall.parse(args[1]);
        if (wall == null) {
            sender.sendMessage(Lang.t("Le mur data doit être 'wan' ou 'lan'.", "The data wall must be 'wan' or 'lan'."));
            return;
        }
        plugin.getConfig().set("data-wall", wall.configName());
        plugin.saveConfig();
        String detail = switch (wall) {
            case WAN -> Lang.t(" : image 848x464, jusqu'à ~9 Mbit/s par spectateur à 10 fps (18 à 20).", ": 848x464 image, up to ~9 Mbit/s per viewer at 10 fps (18 to 20).")
                    + Lang.t(" Lisible d'environ 1,4 à 3,2 blocs sur un écran 1080p (FOV 70).", " Readable from about 1.4 to 3.2 blocks on a 1080p display (FOV 70).");
            case LAN -> Lang.t(" : image 1232x720, jusqu'à ~19 Mbit/s par spectateur à 10 fps (38 à 20).", ": 1232x720 image, up to ~19 Mbit/s per viewer at 10 fps (38 to 20).")
                    + Lang.t(" Le mur entier doit être visible et lisible : sur un écran 1080p, c'est", " The whole wall must be visible and readable: on a 1080p display, that is")
                    + Lang.t(" seulement d'environ 2,1 à 3,1 blocs (FOV 70).", " only about 2.1 to 3.1 blocks (FOV 70).");
        };
        boolean data = RenderMode.fromConfig(plugin.getConfig()) == RenderMode.DATA;
        sender.sendMessage(Lang.t("[MinecraftVideo] Mur data enregistré : ", "[MinecraftVideo] Data wall saved: ") + wall.configName() + ", "
                + wall.width() + "x" + wall.height() + Lang.t(" cartes décodées par ", " maps decoded by ") + wall.effect() + detail
                + (data ? Lang.t(" S'applique au prochain /video play, /photo ou /stream.", " Applies to the next /video play, /photo or /stream.")
                        : Lang.t(" Utilisé dès que /", " Used as soon as /") + label + Lang.t(" render data est actif.", " render data is active.")));
    }

    // /vmc omp [default|passive|active] : OMP_WAIT_POLICY de mcmm (config omp-wait-policy). Mode Java :
    // des le prochain /video play ; C-Daemon : redemarre le demon (la video en cours s'arrete).
    private void handleOmp(CommandSender sender, String label, String[] args) {
        String cur = McmmDaemon.ompPolicy(plugin.getConfig());
        if (args.length < 2) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Politique d'attente OpenMP : ", "[MinecraftVideo] OpenMP wait policy: ") + cur
                    + Lang.t(". Pour changer : /", ". To change: /") + label + " omp <default|passive|active>");
            return;
        }
        String v = args[1].toLowerCase(Locale.ROOT);
        if (!v.equals("default") && !v.equals("passive") && !v.equals("active")) {
            sender.sendMessage(Lang.t("omp doit être default, passive ou active.", "omp must be default, passive or active."));
            return;
        }
        plugin.getConfig().set("omp-wait-policy", v);
        plugin.saveConfig();
        if (plugin.isDaemonMode() && plugin.getDaemon() != null) {
            plugin.getDaemon().stop();
            plugin.getDaemon().start();
        }
        sender.sendMessage(Lang.t("[MinecraftVideo] Politique d'attente OpenMP enregistrée : ", "[MinecraftVideo] OpenMP wait policy saved: ") + v + (plugin.isDaemonMode()
                ? Lang.t(" (daemon C redémarré).", " (C daemon restarted).") : Lang.t(" (au prochain /video play).", " (at the next /video play).")));
    }

    // /vmc hwaccel [none|vaapi] : decodage video par le GPU dans ffmpeg (config ffmpeg-hwaccel).
    // vaapi = Intel/AMD sous Linux, l'utilisateur du serveur doit pouvoir ouvrir /dev/dri/renderD128
    // (groupe render). Mode Java : des le prochain /video play ; C-Daemon : redemarre le demon
    // (la video en cours s'arrete).
    private void handleHwaccel(CommandSender sender, String label, String[] args) {
        String cur = plugin.getConfig().getString("ffmpeg-hwaccel", "none");
        if (args.length < 2) {
            sender.sendMessage("[MinecraftVideo] hwaccel ffmpeg : " + cur + Lang.t(". Pour changer : /", ". To change: /") + label + " hwaccel <none|vaapi>");
            return;
        }
        String v = args[1].toLowerCase(Locale.ROOT);
        if (!v.matches("[a-z0-9_]{1,40}")) {
            sender.sendMessage(Lang.t("hwaccel doit être none, vaapi ou un nom de -hwaccel ffmpeg.", "hwaccel must be none, vaapi or an ffmpeg -hwaccel name."));
            return;
        }
        plugin.getConfig().set("ffmpeg-hwaccel", v);
        plugin.saveConfig();
        if (plugin.isDaemonMode() && plugin.getDaemon() != null) {
            plugin.getDaemon().stop();
            plugin.getDaemon().start();
        }
        sender.sendMessage(Lang.t("[MinecraftVideo] hwaccel ffmpeg enregistré : ", "[MinecraftVideo] ffmpeg hwaccel saved: ") + v + (plugin.isDaemonMode()
                ? Lang.t(" (daemon C redémarré).", " (C daemon restarted).") : Lang.t(" (au prochain /video play).", " (at the next /video play).")));
    }

    // /vmc snapshot [n] [ticks] : ecrit le mur tel qu'envoye aux joueurs (ids de couleur de map),
    // n fois toutes les <ticks> ticks (defaut 1 fois). A decoder avec tools/vmc_decode.py.
    private void handleSnapshot(CommandSender sender, String[] args) {
        int n = 1, every = 20;
        try {
            if (args.length >= 2) n = Math.max(1, Math.min(200, Integer.parseInt(args[1])));
            if (args.length >= 3) every = Math.max(1, Integer.parseInt(args[2]));
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("Utilisation : /vmc snapshot [nombre] [intervalle-en-ticks]", "Usage: /vmc snapshot [count] [interval-in-ticks]"));
            return;
        }
        java.nio.file.Path base = plugin.getDataFolder().toPath().resolve("snapshots");
        String meta = "daemon=" + plugin.isDaemonMode()
                + "\nrender=" + RenderMode.fromConfig(plugin.getConfig()).configName()
                + "\nwall=" + RenderMode.DataWall.fromConfig(plugin.getConfig()).configName()
                + "\nqmin=" + plugin.getConfig().getInt("data-qmin", 32) + "\n";
        final int total = n;
        int[] done = {0};
        Runnable shot = () -> {
            try {
                java.nio.file.Path dir = FrameSnapshot.write(base, meta + "shot=" + (done[0] + 1) + "/" + total + "\n");
                if (done[0] == 0 || done[0] == total - 1) {
                    sender.sendMessage("[MinecraftVideo] Capture " + (done[0] + 1) + "/" + total + " -> " + dir);
                }
            } catch (java.io.IOException e) {
                sender.sendMessage(Lang.t("[MinecraftVideo] Capture échouée : ", "[MinecraftVideo] Capture failed: ") + e.getMessage());
            }
            done[0]++;
        };
        if (n == 1) {
            shot.run();
            return;
        }
        org.bukkit.scheduler.BukkitTask[] task = new org.bukkit.scheduler.BukkitTask[1];
        task[0] = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            shot.run();
            if (done[0] >= total) task[0].cancel();
        }, 0L, every);
    }

    // /vmc qmin [0-255] : plancher du pas de quantification du rendu data (config data-qmin).
    // 0 = le q le plus fin qui tient (historique). Plus haut = image un peu plus grossiere mais
    // moins de bits, donc plus de tuiles inchangees et moins d'octets (et de chiffrement) par joueur.
    private void handleQmin(CommandSender sender, String label, String[] args) {
        int cur = plugin.getConfig().getInt("data-qmin", 32);
        if (args.length < 2) {
            sender.sendMessage("[MinecraftVideo] qmin data : " + cur + Lang.t(" (0 = le q le plus fin qui tient, défaut 32).", " (0 = the finest q that fits, default 32)."));
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " qmin <0-255>");
            return;
        }
        int v;
        try {
            v = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            v = -1;
        }
        if (v < 0 || v > 255) {
            sender.sendMessage(Lang.t("qmin doit être un nombre entier de 0 à 255.", "qmin must be a whole number from 0 to 255."));
            return;
        }
        plugin.getConfig().set("data-qmin", v);
        plugin.saveConfig();
        sender.sendMessage(Lang.t("[MinecraftVideo] qmin data enregistré : ", "[MinecraftVideo] Data qmin saved: ") + v + Lang.t(". Daemon : dès la prochaine image ;", ". Daemon: from the next frame;")
                + Lang.t(" lecture Java : au prochain /video play.", " Java playback: at the next /video play."));
    }

    // /vmc skip [off|0-10000] [refresh-frames] : macroblocs inchanges du rendu data (config data-skip,
    // data-refresh-frames). Le client garde ce qu'il affichait (pack 1.1.11+) : moins de bits, donc
    // moins de tuiles a renvoyer. Le nombre = tolerance en % au-dela de l'erreur du codage.
    private void handleSkip(CommandSender sender, String label, String[] args) {
        if (args.length < 2) {
            int cur = McmmDaemon.dataSkip(plugin.getConfig());
            sender.sendMessage("[MinecraftVideo] Saut data : " + (cur < 0 ? "off" : cur + "%")
                    + Lang.t(", rafraîchissement toutes les ", ", refresh every ") + plugin.getConfig().getInt("data-refresh-frames", 40) + Lang.t(" images.", " frames."));
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + Lang.t(" skip <off|0-10000> [images-entre-rafraîchissements]", " skip <off|0-10000> [frames-between-refreshes]"));
            return;
        }
        String v = args[1].toLowerCase(Locale.ROOT);
        if (!v.equals("off")) {
            int n;
            try {
                n = Integer.parseInt(v);
            } catch (NumberFormatException e) {
                n = -1;
            }
            if (n < 0 || n > 10000) {
                sender.sendMessage(Lang.t("skip doit être off ou un nombre entier de 0 à 10000.", "skip must be off or a whole number from 0 to 10000."));
                return;
            }
            v = Integer.toString(n);
        }
        plugin.getConfig().set("data-skip", v);
        if (args.length >= 3) {
            try {
                int r = Integer.parseInt(args[2]);
                if (r >= 1 && r <= 100000) plugin.getConfig().set("data-refresh-frames", r);
            } catch (NumberFormatException ignored) {
                // garde l'ancienne valeur
            }
        }
        plugin.saveConfig();
        sender.sendMessage(Lang.t("[MinecraftVideo] Saut data enregistré : ", "[MinecraftVideo] Data skip saved: ") + v + Lang.t(". Daemon : dès la prochaine image ;", ". Daemon: from the next frame;")
                + Lang.t(" lecture Java : au prochain /video play.", " Java playback: at the next /video play."));
    }

    // /vmc avsync [ms] : affiche ou regle/persiste le delai de sync A/V (combien de contenu
    // audio est saute pour compenser le buffering du client SVC, cf config.yml)
    // Chaque moteur a le sien : pcm-av-sync-delay-ms (latence du vocodeur) ou av-sync-delay-ms (SVC).
    private void handleAvsync(CommandSender sender, String label, String[] args) {
        boolean pcm = AudioBackend.fromConfig(plugin.getConfig().getString("audio-backend", "pcm")) == AudioBackend.PCM;
        String key = pcm ? "pcm-av-sync-delay-ms" : "av-sync-delay-ms";
        int cur = plugin.getConfig().getInt(key, pcm ? 50 : 200);
        if (args.length < 2) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Délai de synchro A/V actuel (moteur ", "[MinecraftVideo] Current A/V sync delay (engine ")
                    + (pcm ? "pcm" : "svc") + ") : " + cur + " ms.");
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " avsync <ms>"
                    + Lang.t(" (son en retard -> augmente, son en avance -> diminue).", " (sound late -> increase, sound early -> decrease)."));
            return;
        }
        int ms;
        try {
            ms = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("<ms> doit être un nombre entier de millisecondes (ex. 200).", "<ms> must be a whole number of milliseconds (e.g. 200)."));
            return;
        }
        if (ms < 0 || ms > 10_000) {
            sender.sendMessage(Lang.t("Le délai de synchro A/V doit être entre 0 et 10000 ms.", "The A/V sync delay must be between 0 and 10000 ms."));
            return;
        }
        plugin.getConfig().set(key, ms);
        plugin.saveConfig();
        sender.sendMessage(Lang.t("[MinecraftVideo] Délai de synchro A/V enregistré (moteur ", "[MinecraftVideo] A/V sync delay saved (engine ")
                + (pcm ? "pcm" : "svc") + ") : " + ms + " ms (avant : "
                + cur + Lang.t("). S'applique au prochain /video play.", "). Applies to the next /video play."));
    }

    // /vmc sub <size|height|depth> [valeur] : affiche ou regle/persiste la geometrie de
    // l'overlay sous-titres (cf config.yml). Prend effet au prochain play.
    private void handleSub(CommandSender sender, String label, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Sous-titres : taille ", "[MinecraftVideo] Subtitles: size ")
                    + plugin.getConfig().getDouble("subtitle-size", 1.0) + Lang.t(", hauteur ", ", height ")
                    + plugin.getConfig().getDouble("subtitle-height", 0.45) + Lang.t(", profondeur ", ", depth ")
                    + plugin.getConfig().getDouble("subtitle-depth", 0.05));
            sender.sendMessage(Lang.t("Pour changer : /", "To change: /") + label + " sub <size|height|depth> <valeur>");
            return;
        }
        String key = args[1].toLowerCase(Locale.ROOT);
        double value;
        try {
            value = Double.parseDouble(args[2]);
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("<valeur> doit être un nombre (ex. 4, 0.1, 0.2).", "<value> must be a number (e.g. 4, 0.1, 0.2)."));
            return;
        }
        String configKey;
        double min;
        double max;
        String unit;
        switch (key) {
            case "size" -> { configKey = "subtitle-size"; min = 0.1; max = 20.0; unit = Lang.t("échelle du texte", "text scale"); }
            // height/depth sont des positions : le negatif est autorise (sous le bord bas,
            // ou derriere le plan de l'ecran)
            case "height" -> { configKey = "subtitle-height"; min = -20.0; max = 20.0; unit = Lang.t("blocs au-dessus du bord bas", "blocks above the bottom edge"); }
            case "depth" -> { configKey = "subtitle-depth"; min = -10.0; max = 10.0; unit = Lang.t("blocs devant l'écran", "blocks in front of the screen"); }
            default -> {
                sender.sendMessage(Lang.t("Le réglage des sous-titres doit être 'size', 'height' ou 'depth'.", "The subtitle setting must be 'size', 'height' or 'depth'."));
                return;
            }
        }
        if (value < min || value > max) {
            sender.sendMessage(key + Lang.t(" doit être entre ", " must be between ") + min + Lang.t(" et ", " and ") + max + ".");
            return;
        }
        plugin.getConfig().set(configKey, value);
        plugin.saveConfig();
        sender.sendMessage(Lang.t("[MinecraftVideo] Sous-titres, ", "[MinecraftVideo] Subtitles, ") + key + Lang.t(" enregistré : ", " saved: ") + value
                + " (" + unit + Lang.t("). S'applique au prochain /video play.", "). Applies to the next /video play."));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return startingWith(KEYWORDS, args[0]);
        }
        if (args.length == 2) {
            return switch (args[0].toLowerCase(Locale.ROOT)) {
                case "audio" -> startingWith(AudioMode.configNames(), args[1]);
                case "sound", "backend" -> startingWith(AudioBackend.configNames(), args[1]);
                case "lang", "language" -> startingWith(List.of("en", "fr"), args[1]);
                case "explain" -> startingWith(List.of("off"), args[1]);
                case "render", "dither" -> startingWith(RenderMode.configNames(), args[1]);
                case "data" -> startingWith(RenderMode.DataWall.configNames(), args[1]);
                case "sub" -> startingWith(List.of("size", "height", "depth"), args[1]);
                case "avsync" -> startingWith(List.of("0", "100", "200", "300", "500"), args[1]);
                case "fps" -> startingWith(List.of("5", "10", "15", "20"), args[1]);
                case "qmin" -> startingWith(List.of("0", "16", "32", "48", "64"), args[1]);
                case "skip" -> startingWith(List.of("off", "0", "50", "100"), args[1]);
                case "patches" -> startingWith(List.of("on", "off"), args[1]);
                case "hwaccel" -> startingWith(List.of("none", "vaapi"), args[1]);
                case "omp" -> startingWith(List.of("default", "passive", "active"), args[1]);
                case "debug", "daemon" -> startingWith(List.of("on", "off"), args[1]);
                default -> List.of();
            };
        }
        return List.of();
    }

    private static List<String> startingWith(List<String> values, String typed) {
        String prefix = typed.toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String v : values) {
            if (v.startsWith(prefix)) {
                matches.add(v);
            }
        }
        return matches;
    }
}
