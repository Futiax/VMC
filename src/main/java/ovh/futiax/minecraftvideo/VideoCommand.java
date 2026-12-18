package ovh.futiax.minecraftvideo;


import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

// Les reglages globaux (taille et fps par defaut, audio, sync, rendu, sous-titres) sont sous
// /vmc (VmcCommand) ; /video ne pilote que la lecture.
// /video play <url-ou-chemin> [w] [h] [fps] [at <x> <y> <z> [yaw]] joue avec les reglages de /vmc (les args priment)
// /video seek <+s|-s|[hh:]mm:ss>            saute ou va a un timecode
// /video subs <list|off|n>                  overlay d'une piste de sous-titres embarquee
// /video stop | pause | resume | status
public final class VideoCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS =
            List.of("play", "queue", "skip", "seek", "subs", "stop",
                    "pause", "resume", "status", "watch");

    static final int MAX_DIMENSION = 16; // maps par axe

    // Le client applique les paquets map-data de sa file reseau une fois par tick client
    // (20 TPS), donc il ne peut afficher que 20 images distinctes par seconde quelle que soit
    // notre vitesse d'envoi. Au dela de 20 on gaspille juste de la bande passante et du CPU
    // mcmm. (A ne remonter que si le serveur tourne avec un /tick rate custom.)
    static final int MAX_FPS = 20;

    private final MinecraftVideoPlugin plugin;

    public VideoCommand(MinecraftVideoPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        // /video watch : cote Java dans les deux modes (le daemon ne connait pas les cameras)
        if (args.length >= 1 && args[0].equalsIgnoreCase("watch")) {
            handleWatch(sender, label, args);
            return true;
        }
        // celui qui lance une video (en data par defaut, config screen-camera) regarde par la
        // camera des que l'ecran apparait
        if (args.length >= 2 && args[0].equalsIgnoreCase("play") && sender instanceof Player p
                && ScreenCamera.autoFor(plugin.getConfig())) {
            ScreenCamera.watchNext(p);
        }
        if (plugin.isDaemonMode()) {
            plugin.getDaemon().forwardCommand(sender, "video", args);
            return true;
        }
        if (args.length == 0) {
            sendUsage(sender, label);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "play" -> handlePlay(sender, label, args);
            case "queue" -> handleQueue(sender, label, args);
            case "skip", "next" -> handleSkip(sender);
            // ancien emplacement des reglages : on dit ou ils sont, sans les executer ici
            case "option", "options" -> sender.sendMessage(Lang.t("[MinecraftVideo] Les réglages sont maintenant dans /vmc", "[MinecraftVideo] Settings are now in /vmc")
                    + (args.length > 1
                            ? ": /vmc " + String.join(" ", Arrays.copyOfRange(args, 1, args.length))
                            : " (essaie /vmc)."));
            case "seek" -> handleSeek(sender, label, args);
            case "subs", "subtitles" -> handleSubs(sender, label, args);
            case "stop" -> handleStop(sender);
            case "pause" -> handlePause(sender);
            case "resume", "unpause" -> handleResume(sender);
            case "status" -> handleStatus(sender);
            default -> sendUsage(sender, label);
        }
        return true;
    }

    // /video watch [on|off] [player] : camera fixe face a l'ecran (ScreenCamera). Sans on/off =
    // bascule. [player] (console, command block, ou autrui) demande minecraftvideo.use, comme le reste.
    private void handleWatch(CommandSender sender, String label, String[] args) {
        String mode = "toggle";
        String name = null;
        for (int i = 1; i < args.length; i++) {
            String a = args[i].toLowerCase(Locale.ROOT);
            if (a.equals("on") || a.equals("off")) {
                mode = a;
            } else {
                name = args[i];
            }
        }
        Player target = name != null ? Bukkit.getPlayerExact(name)
                : sender instanceof Player p ? p : null;
        if (target == null) {
            sender.sendMessage(name != null ? Lang.t("[MinecraftVideo] Aucun joueur en ligne nommé ", "[MinecraftVideo] No online player named ") + name + "."
                    : Lang.t("Utilisation : /", "Usage: /") + label + Lang.t(" watch [on|off] <joueur>", " watch [on|off] <player>"));
            return;
        }
        boolean on = mode.equals("on") || (mode.equals("toggle") && !ScreenCamera.isWatching(target));
        if (!on) {
            sender.sendMessage(ScreenCamera.unwatch(target) ? Lang.t("[MinecraftVideo] Caméra libérée.", "[MinecraftVideo] Camera released.")
                    : "[MinecraftVideo] " + target.getName() + Lang.t(" n'utilise pas la caméra de l'écran.", " is not using the screen camera."));
            return;
        }
        String error = ScreenCamera.watch(target);
        if (error != null) {
            sender.sendMessage("[MinecraftVideo] " + error);
        } else if (sender != target) {
            sender.sendMessage("[MinecraftVideo] " + target.getName() + Lang.t(" regarde maintenant par la caméra de l'écran.", " is now watching through the screen camera."));
        }
    }

    private void handlePlay(CommandSender sender, String label, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label + Lang.t(" play <url-ou-chemin> [l] [h] [fps] [at <x> <y> <z> [yaw]]", " play <url-or-path> [w] [h] [fps] [at <x> <y> <z> [yaw]]"));
            return;
        }
        // devant le joueur, ou a la position "at x y z [yaw]" (console, command block)
        PlayOrigin origin;
        try {
            origin = PlayOrigin.resolve(sender, args);
        } catch (IllegalArgumentException e) {
            sender.sendMessage("[MinecraftVideo] " + e.getMessage());
            return;
        }
        args = origin.args;
        Player player = origin.player;
        String busy = plugin.busyReason();
        if (busy != null) {
            sender.sendMessage(Lang.t("Impossible de lancer : ", "Cannot start: ") + busy + "."
                    + " Utilise /" + label + Lang.t(" queue add pour la mettre en file, ou /", " queue add to queue it, or /")
                    + label + Lang.t(" stop d'abord.", " stop first."));
            return;
        }

        // Bukkit ne vire PAS les guillemets : /video play "http://..." donne un token qui les
        // garde, et ffmpeg le prend alors pour un nom de fichier bidon. On les enleve pour que
        // mettre l'URL entre guillemets soit sans consequence.
        String source = stripSurroundingQuotes(args[1]);
        int width = plugin.getConfig().getInt("default-width", 4);
        int height = plugin.getConfig().getInt("default-height", 3);
        int fps = plugin.getConfig().getInt("default-fps", 10);
        try {
            if (args.length >= 3) {
                width = Integer.parseInt(args[2]);
            }
            if (args.length >= 4) {
                height = Integer.parseInt(args[3]);
            }
            if (args.length >= 5) {
                fps = Integer.parseInt(args[4]);
            }
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("[l], [h] et [fps] doivent être des nombres entiers.", "[w], [h] and [fps] must be whole numbers."));
            return;
        }
        // en rendu data la taille est de toute facon forcee au mur data (PlaybackSession) : ne
        // pas refuser une taille qui sera ignoree
        boolean data = RenderMode.fromConfig(plugin.getConfig()) == RenderMode.DATA;
        if (!data && (width < 1 || width > MAX_DIMENSION || height < 1 || height > MAX_DIMENSION)) {
            sender.sendMessage(Lang.t("La taille de l'écran doit être entre 1x1 et ", "The screen size must be between 1x1 and ")
                    + MAX_DIMENSION + "x" + MAX_DIMENSION + Lang.t(" cartes.", " maps."));
            return;
        }
        if (fps < 1 || fps > MAX_FPS) {
            sender.sendMessage(Lang.t("Les fps doivent être entre 1 et ", "fps must be between 1 and ") + MAX_FPS + ".");
            return;
        }

        String mcmmPath = plugin.resolveMcmmPath();
        String palettePath = plugin.resolvePalettePath();
        if (mcmmPath == null) {
            sender.sendMessage(Lang.t("mcmm n'est pas disponible pour cette plateforme. Compile-le depuis", "mcmm is not available for this platform. Build it from")
                    + Lang.t(" 'c version/' et renseigne mcmm-path dans la config du plugin.", " 'c version/' and set mcmm-path in the plugin config."));
            return;
        }
        if (palettePath == null) {
            sender.sendMessage(Lang.t("La palette de couleurs est introuvable. Renseigne palette-path dans la config du plugin.", "The color palette was not found. Set palette-path in the plugin config."));
            return;
        }
        // Reference de cache pour cette lecture directe (relachee par la session a sa fin) ;
        // on la defait si on perd la course pour devenir la session active.
        plugin.getMediaCache().reference(source);
        PlaybackSession session = new PlaybackSession(plugin,
                player != null ? player.getUniqueId() : PlayOrigin.CONSOLE_ID,
                player != null ? player.getName() : sender.getName(), origin.anchor,
                mcmmPath, palettePath, source, width, height, fps,
                plugin.buildAudioSettings());
        if (!plugin.trySetActiveSession(session)) {
            plugin.getMediaCache().release(source);
            sender.sendMessage(Lang.t("Une vidéo est déjà en cours. Utilise /", "A video is already playing. Use /") + label + Lang.t(" stop d'abord.", " stop first."));
            return;
        }
        // viewers = tout le monde en ligne maintenant, les late joiners passent par JoinListener
        session.start(plugin.getServer().getOnlinePlayers());
        sender.sendMessage(Lang.t("[MinecraftVideo] Lancement de ", "[MinecraftVideo] Starting ") + source + Lang.t(" sur un écran de ", " on a screen of ")
                + session.getScreenWidth() + "x" + session.getScreenHeight()
                + Lang.t(" cartes à ", " maps at ") + fps + " fps...");
    }

    // /video queue [add <src>|list|remove <n>|clear] : gestion de la file
    private void handleQueue(CommandSender sender, String label, String[] args) {
        PlaylistManager playlist = plugin.getPlaylist();
        String sub = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "list";
        switch (sub) {
            case "add" -> {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(Lang.t("Seul un joueur peut mettre une vidéo en file (il faut une position pour l'écran).", "Only a player can queue a video (the screen needs a position)."));
                    return;
                }
                if (args.length < 3) {
                    sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label + Lang.t(" queue add <url-ou-chemin>", " queue add <url-or-path>"));
                    return;
                }
                String source = stripSurroundingQuotes(args[2]);
                int position = playlist.add(source, player);
                if (plugin.getActiveSession() == null) {
                    playlist.advance(); // rien ne joue : on lance tout de suite
                } else {
                    sender.sendMessage(Lang.t("[MinecraftVideo] Ajoutée à la file en position ", "[MinecraftVideo] Added to the queue at position ") + position
                            + " : " + PlaylistManager.shorten(source));
                }
            }
            case "list" -> {
                if (playlist.isEmpty()) {
                    sender.sendMessage(Lang.t("[MinecraftVideo] La file est vide.", "[MinecraftVideo] The queue is empty.")
                            + Lang.t(" Ajoute avec /", " Add with /") + label + Lang.t(" queue add <url-ou-chemin>.", " queue add <url-or-path>."));
                    return;
                }
                sender.sendMessage(Lang.t("[MinecraftVideo] File (", "[MinecraftVideo] Queue (") + playlist.size() + ") :");
                for (String line : playlist.describe()) {
                    sender.sendMessage("  " + line);
                }
            }
            case "clear" -> {
                int n = playlist.size();
                playlist.clear();
                sender.sendMessage(Lang.t("[MinecraftVideo] File vidée (", "[MinecraftVideo] Queue cleared (") + n + Lang.t(" élément(s) retiré(s)).", " item(s) removed)."));
            }
            case "remove" -> {
                int position;
                try {
                    position = args.length >= 3 ? Integer.parseInt(args[2]) : -1;
                } catch (NumberFormatException e) {
                    position = -1;
                }
                if (position < 1) {
                    sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label + " queue remove <position>"
                            + " (voir /" + label + " queue list)");
                    return;
                }
                PlaylistManager.QueueItem removed = playlist.remove(position);
                sender.sendMessage(removed != null
                        ? Lang.t("[MinecraftVideo] Retiré n°", "[MinecraftVideo] Removed #") + position + " : "
                                + PlaylistManager.shorten(removed.source())
                        : Lang.t("Pas d'élément n°", "No item #") + position + Lang.t(" (la file en contient ", " (the queue holds ")
                                + playlist.size() + Lang.t(" élément(s)).", " item(s))."));
            }
            default -> sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label
                    + Lang.t(" queue [add <url-ou-chemin>|list|remove <n>|clear]", " queue [add <url-or-path>|list|remove <n>|clear]"));
        }
    }

    // /video skip : termine la video en cours, l'item suivant de la file demarre
    private void handleSkip(CommandSender sender) {
        PlaybackSession session = plugin.getActiveSession();
        if (session == null) {
            sender.sendMessage(Lang.t("Aucune vidéo en cours.", "No video playing."));
            return;
        }
        boolean hasNext = !plugin.getPlaylist().isEmpty();
        session.stop(); // clearSession() enchaine la file tout seul
        sender.sendMessage(hasNext
                ? Lang.t("[MinecraftVideo] Vidéo passée, lancement de la suivante...", "[MinecraftVideo] Video skipped, starting the next one...")
                : Lang.t("[MinecraftVideo] Vidéo passée (la file est vide : arrêt).", "[MinecraftVideo] Video skipped (the queue is empty: stopping)."));
    }

    // enleve une paire de guillemets (simples ou doubles) qui entoure la chaine
    static String stripSurroundingQuotes(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            if ((first == '"' || first == '\'') && s.charAt(s.length() - 1) == first) {
                return s.substring(1, s.length() - 1);
            }
        }
        return s;
    }

    // /video seek <+s|-s|[hh:]mm:ss> : saut relatif ou absolu
    private void handleSeek(CommandSender sender, String label, String[] args) {
        PlaybackSession session = plugin.getActiveSession();
        if (session == null) {
            sender.sendMessage(Lang.t("Aucune vidéo en cours.", "No video playing."));
            return;
        }
        // Un direct ne se navigue pas : ce qui joue est une tranche, et les precedentes
        // sont deja effacees du disque.
        if (plugin.isLive()) {
            sender.sendMessage(Lang.t("Impossible de se déplacer dans un direct.", "Cannot seek in a live stream."));
            return;
        }
        // Une photo non plus : son thread de lecture est gare, personne ne consommerait le
        // pendingSeek et le joueur lirait "Seeking to ..." sans que rien ne bouge.
        if (session.isStill()) {
            sender.sendMessage(Lang.t("Impossible de se déplacer dans une photo.", "Cannot seek in a photo."));
            return;
        }
        if (args.length < 2) {
            sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label + Lang.t(" seek <+secondes|-secondes|[hh:]mm:ss>", " seek <+seconds|-seconds|[hh:]mm:ss>"));
            sender.sendMessage("  ex. : /" + label + " seek +10   /" + label + " seek -10   /"
                    + label + " seek 1:23");
            return;
        }
        String arg = args[1];
        long targetMillis;
        try {
            if (arg.startsWith("+") || arg.startsWith("-")) {
                // saut relatif en secondes, signe compris
                targetMillis = session.getPositionMillis() + Long.parseLong(arg) * 1000L;
            } else {
                targetMillis = parseTimestampMillis(arg);
            }
        } catch (NumberFormatException e) {
            sender.sendMessage("Temps invalide '" + arg + Lang.t("'. Utilise +10, -10, 90, 1:30 ou 1:02:03.", "'. Use +10, -10, 90, 1:30 or 1:02:03."));
            return;
        }
        targetMillis = Math.max(0, targetMillis);
        if (session.seekTo(targetMillis)) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Déplacement à ", "[MinecraftVideo] Seeking to ")
                    + PlaybackSession.formatTimestamp(targetMillis) + "...");
        } else {
            sender.sendMessage(Lang.t("Aucune vidéo en cours.", "No video playing."));
        }
    }

    // /video subs list : liste les pistes de sous-titres embarquees de la source
    // /video subs <n>  : affiche la piste n (en overlay sur le bas de l'ecran)
    // /video subs off  : coupe les sous-titres
    //
    // list et <n> font un ffprobe de la source, qui peut bloquer sur une URL, donc le sondage
    // part hors main thread ; l'action et le message de retour reviennent sur le main.
    private void handleSubs(CommandSender sender, String label, String[] args) {
        PlaybackSession session = plugin.getActiveSession();
        if (session == null) {
            sender.sendMessage(Lang.t("Aucune vidéo en cours.", "No video playing."));
            return;
        }
        String sub = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "list";
        if (sub.equals("off") || sub.equals("none")) {
            sender.sendMessage(session.disableSubtitles()
                    ? Lang.t("[MinecraftVideo] Sous-titres désactivés.", "[MinecraftVideo] Subtitles off.")
                    : Lang.t("Les sous-titres sont déjà désactivés.", "Subtitles are already off."));
            return;
        }
        if (sub.equals("list")) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Recherche des pistes de sous-titres...", "[MinecraftVideo] Looking for subtitle tracks..."));
            runAsyncThenSync(session, session::getSubtitleTracks, tracks -> {
                if (tracks.isEmpty()) {
                    sender.sendMessage(Lang.t("[MinecraftVideo] Aucune piste de sous-titres intégrée", "[MinecraftVideo] No embedded subtitle track")
                            + Lang.t(" (ou la source n'a pas pu être analysée).", " (or the source could not be analyzed)."));
                    return;
                }
                sender.sendMessage(Lang.t("[MinecraftVideo] Pistes de sous-titres (", "[MinecraftVideo] Subtitle tracks (") + tracks.size() + ") :");
                for (SubtitleTrack track : tracks) {
                    sender.sendMessage("  " + track.describe());
                }
                sender.sendMessage(Lang.t("Affiche-en une avec /", "Show one with /") + label + Lang.t(" subs <n>, masque avec /", " subs <n>, hide with /")
                        + label + " subs off.");
            });
            return;
        }
        // /video subs <n>
        int index;
        try {
            index = Integer.parseInt(sub);
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label + Lang.t(" subs <list|off|numéro-de-piste>", " subs <list|off|track-number>"));
            return;
        }
        if (index < 0) {
            sender.sendMessage(Lang.t("Le numéro de piste doit être 0 ou plus (voir /", "The track number must be 0 or more (see /")
                    + label + " subs list).");
            return;
        }
        sender.sendMessage(Lang.t("[MinecraftVideo] Chargement de la piste de sous-titres ", "[MinecraftVideo] Loading subtitle track ") + index + "...");
        runAsyncThenSync(session, session::getSubtitleTracks, tracks -> {
            if (index >= tracks.size()) {
                sender.sendMessage(Lang.t("Pas de piste de sous-titres ", "No subtitle track ") + index + Lang.t(" (nombre de pistes dans la source : ", " (number of tracks in the source: ")
                        + tracks.size() + " ; voir /" + label + " subs list).");
                return;
            }
            SubtitleTrack track = tracks.get(index);
            if (!track.textBased()) {
                sender.sendMessage(Lang.t("La piste ", "Track ") + index + " (" + track.codec()
                        + Lang.t(") est une piste de sous-titres en images, non prise en charge", ") is an image subtitle track, not supported")
                        + Lang.t(" (seules les pistes texte peuvent être affichées).", " (only text tracks can be shown)."));
                return;
            }
            if (!session.setSubtitleTrack(index)) {
                sender.sendMessage(Lang.t("La vidéo n'est plus en cours.", "The video is no longer playing."));
                return;
            }
            sender.sendMessage(Lang.t("[MinecraftVideo] Sous-titres affichés : ", "[MinecraftVideo] Subtitles shown: ") + track.describe());
        });
    }

    // Lance work sur un thread async, puis livre son resultat a then sur le main thread, mais
    // SEULEMENT si session est toujours la session active (comme ca un sondage de l'ANCIENNE
    // video ne peut pas s'appliquer a une NOUVELLE qui aurait demarre entre temps). Le ffprobe
    // bloquant reste hors du main thread, l'action et le message restent dessus.
    private <T> void runAsyncThenSync(PlaybackSession session,
                                      java.util.function.Supplier<T> work,
                                      java.util.function.Consumer<T> then) {
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            T result = work.get();
            if (!plugin.isEnabled()) {
                return; // plugin desactive pendant le sondage, rien a livrer
            }
            try {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (plugin.getActiveSession() == session && !session.isStopped()) {
                        then.accept(result);
                    }
                });
            } catch (IllegalStateException | org.bukkit.plugin.IllegalPluginAccessException e) {
                // desactive entre le check et le schedule, le resultat ne sert plus a rien
            }
        });
    }

    // parse "90", "1:30" ou "1:02:03" en millis
    private static long parseTimestampMillis(String s) {
        String[] parts = s.split(":");
        if (parts.length > 3 || parts.length == 0) {
            throw new NumberFormatException(s);
        }
        long total = 0;
        for (String part : parts) {
            int v = Integer.parseInt(part);
            if (v < 0 || (parts.length > 1 && part.length() > 2)) {
                throw new NumberFormatException(s);
            }
            total = total * 60 + v;
        }
        return total * 1000L;
    }

    private void handleStop(CommandSender sender) {
        // On vide la file D'ABORD pour que clearSession() n'ait rien a relancer :
        // stop veut dire stop, contrairement a /video skip.
        int dropped = plugin.getPlaylist().size();
        plugin.getPlaylist().clear();
        PlaybackSession session = plugin.getActiveSession();
        if (session == null) {
            sender.sendMessage(dropped > 0
                    ? Lang.t("[MinecraftVideo] File vidée (", "[MinecraftVideo] Queue cleared (") + dropped + Lang.t(" élément(s)).", " item(s)).")
                    : Lang.t("Aucune vidéo en cours.", "No video playing."));
            return;
        }
        session.stop();
        sender.sendMessage(Lang.t("[MinecraftVideo] Vidéo arrêtée.", "[MinecraftVideo] Video stopped.")
                + (dropped > 0 ? Lang.t(" File vidée (", " Queue cleared (") + dropped + Lang.t(" élément(s)).", " item(s)).") : ""));
    }

    private void handlePause(CommandSender sender) {
        PlaybackSession session = plugin.getActiveSession();
        if (session == null) {
            sender.sendMessage(Lang.t("Aucune vidéo en cours.", "No video playing."));
            return;
        }
        if (session.isStill()) {
            sender.sendMessage(Lang.t("Une photo ne se met pas en pause.", "A photo cannot be paused."));
            return;
        }
        if (session.pause()) {
            sender.sendMessage(Lang.t("[MinecraftVideo] En pause.", "[MinecraftVideo] Paused."));
        } else {
            sender.sendMessage(Lang.t("Déjà en pause.", "Already paused."));
        }
    }

    private void handleResume(CommandSender sender) {
        PlaybackSession session = plugin.getActiveSession();
        if (session == null) {
            sender.sendMessage(Lang.t("Aucune vidéo en cours.", "No video playing."));
            return;
        }
        if (session.isStill()) {
            sender.sendMessage(Lang.t("Une photo n'a pas de lecture à reprendre.", "A photo has no playback to resume."));
            return;
        }
        if (session.resume()) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Lecture reprise.", "[MinecraftVideo] Playback resumed."));
        } else {
            sender.sendMessage(Lang.t("La vidéo n'est pas en pause.", "The video is not paused."));
        }
    }

    private void handleStatus(CommandSender sender) {
        PlaybackSession session = plugin.getActiveSession();
        if (session == null) {
            sender.sendMessage(Lang.t("Aucune vidéo en cours.", "No video playing."));
            return;
        }
        sender.sendMessage(Lang.t("[MinecraftVideo] État :", "[MinecraftVideo] Status:"));
        for (String line : session.describeStatus()) {
            sender.sendMessage("  " + line);
        }
    }

    private void sendUsage(CommandSender sender, String label) {
        sender.sendMessage(Lang.t("Utilisation :", "Usage:"));
        sender.sendMessage("  /" + label + Lang.t(" play <url-ou-chemin> [l] [h] [fps] [at <x> <y> <z> [yaw]]", " play <url-or-path> [w] [h] [fps] [at <x> <y> <z> [yaw]]"));
        sender.sendMessage("  /" + label + Lang.t(" queue [add <source>|list|remove <n>|clear] : file d'attente", " queue [add <source>|list|remove <n>|clear]: queue"));
        sender.sendMessage("  /" + label + Lang.t(" skip : passer à la vidéo suivante de la file", " skip: go to the next video in the queue"));
        sender.sendMessage("  /" + label + Lang.t(" seek <+s|-s|[hh:]mm:ss> : avancer, reculer ou aller à un temps", " seek <+s|-s|[hh:]mm:ss>: forward, back or jump to a time"));
        sender.sendMessage("  /" + label + Lang.t(" subs <list|off|n> : sous-titres intégrés", " subs <list|off|n>: embedded subtitles"));
        sender.sendMessage("  /" + label + " stop | pause | resume | status");
        sender.sendMessage(Lang.t("Réglages (taille par défaut, fps, audio, synchro, rendu, sous-titres) : /vmc", "Settings (default size, fps, audio, sync, rendering, subtitles): /vmc"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                if (sub.startsWith(prefix)) {
                    matches.add(sub);
                }
            }
            return matches;
        }
        // /video queue <add|list|remove|clear>
        if (args.length == 2 && args[0].equalsIgnoreCase("queue")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();
            for (String v : List.of("add", "list", "remove", "clear")) {
                if (v.startsWith(prefix)) {
                    matches.add(v);
                }
            }
            return matches;
        }
        // /video seek <...> : les sauts les plus courants
        if (args.length == 2 && args[0].equalsIgnoreCase("seek")) {
            List<String> matches = new ArrayList<>();
            for (String v : List.of("+10", "-10", "0:00")) {
                if (v.startsWith(args[1])) {
                    matches.add(v);
                }
            }
            return matches;
        }
        // /video subs <list|off|n> : les numeros de piste viennent de /video subs list (sonder
        // ici bloquerait le main thread), donc uniquement les mots-cles
        if (args.length == 2 && args[0].equalsIgnoreCase("subs")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();
            for (String v : List.of("list", "off")) {
                if (v.startsWith(prefix)) {
                    matches.add(v);
                }
            }
            return matches;
        }
        return List.of();
    }
}
