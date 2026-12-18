package ovh.futiax.minecraftvideo;


import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import ovh.futiax.minecraftvideo.explain.ExplainGraph;
import ovh.futiax.minecraftvideo.pcm.PcmFeed;

// Plugin VMC : joue des videos, des photos et des directs sur des ecrans map virtuels en jeu,
// avec le son (pcm sans mod par defaut, ou Simple Voice Chat). Plugin autonome : son resource
// pack, sa config, ses natifs (mcmm). MCDATA (Futiax/MCDATA, plugin a part) s'en sert s'il est
// installe : resolveMcmmPath/resolvePalettePath, getMediaCache, getTools et le paquet pcm sont
// son API, a garder stables.
// Tout est virtuel : fake entity ids, fake map ids, paquets uniquement. Rien n'est ecrit
// dans le monde ni sur le disque (sauf le cache de MediaCache).
//
// packetevents est un plugin installe a part (depend dure dans plugin.yml) donc il gere son
// propre cycle de vie : on n'appelle JAMAIS setAPI/load/init/terminate, seulement getAPI().
public final class MinecraftVideoPlugin extends JavaPlugin {

    private NativeInstaller nativeInstaller;            // mcmm + palette extraits du jar
    private ResourcePackService resourcePack;
    private ExplainGraph explainGraph;                  // /vmc explain

    private volatile PlaybackSession activeSession;     // une seule session a la fois
    private final PlaylistManager playlist = new PlaylistManager(this);     // FIFO + auto-advance
    private MediaCache mediaCache;                      // null tant que onEnable n'a pas lu la config
    private PostEffects postEffects;
    private VoicechatHook voicechatHook;                // null si SVC pas installe
    private PacketListenerCommon controlBarListener;    // garde pour l'unregister au disable
    private YtDlpResolver ytDlpResolver;                // partage avec /stream
    private LiveStream liveStream;                      // non-null pendant un /stream
    private ToolInstaller tools;                        // ffmpeg/ffprobe + yt-dlp
    private McmmDaemon daemon;                          // pont vers mcmm --daemon
    private volatile boolean daemonMode;                // true = tout passe par le demon C

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Lang.load(getConfig());

        nativeInstaller = new NativeInstaller(this);
        nativeInstaller.install();
        nativeInstaller.applyConfigOverrides();

        resourcePack = new ResourcePackService(this);
        resourcePack.enable();
        explainGraph = new ExplainGraph(this);

        postEffects = new PostEffects(this, getConfig().getString("post-effect", ""));
        purgePhotoClips();  // clips temporaires laisses par un arret brutal

        // Resolution des outils externes en tache de fond : onEnable ne doit pas attendre un
        // telechargement de ~130 Mo (ffmpeg), et le serveur doit pouvoir demarrer sans.
        tools = new ToolInstaller(getLogger(), getDataFolder().toPath(),
                getConfig().getBoolean("youtube-support", true),
                getConfig().getString("yt-dlp-path", ""),
                getConfig().getString("ffmpeg-path", "ffmpeg"),
                getConfig().getBoolean("ffmpeg-autodownload", true));
        tools.start();
        ytDlpResolver = new YtDlpResolver(tools, getLogger());
        mediaCache = new MediaCache(getLogger(), getDataFolder().toPath(),
                getConfig().getBoolean("cache-remote-sources", true),
                getConfig().getInt("cache-max-size-mb", 2048),
                ytDlpResolver);

        PluginCommand command = getCommand("video");
        if (command != null) {
            VideoCommand videoCommand = new VideoCommand(this);
            command.setExecutor(videoCommand);
            command.setTabCompleter(videoCommand);
        } else {
            getLogger().severe(Lang.t("La commande 'video' manque dans plugin.yml !", "The 'video' command is missing from plugin.yml!"));
        }

        PluginCommand photo = getCommand("photo");
        if (photo != null) {
            PhotoCommand photoCommand = new PhotoCommand(this);
            photo.setExecutor(photoCommand);
            photo.setTabCompleter(photoCommand);
        } else {
            getLogger().severe(Lang.t("La commande 'photo' manque dans plugin.yml !", "The 'photo' command is missing from plugin.yml!"));
        }

        PluginCommand stream = getCommand("stream");
        if (stream != null) {
            StreamCommand streamCommand = new StreamCommand(this);
            stream.setExecutor(streamCommand);
            stream.setTabCompleter(streamCommand);
        } else {
            getLogger().severe(Lang.t("La commande 'stream' manque dans plugin.yml !", "The 'stream' command is missing from plugin.yml!"));
        }

        PluginCommand vmc = getCommand("vmc");
        if (vmc != null) {
            VmcCommand vmcCommand = new VmcCommand(this);
            vmc.setExecutor(vmcCommand);
            vmc.setTabCompleter(vmcCommand);
        } else {
            getLogger().severe(Lang.t("La commande 'vmc' manque dans plugin.yml !", "The 'vmc' command is missing from plugin.yml!"));
        }

        PluginCommand slots = getCommand("slots");
        if (slots != null) {
            SlotsCommand slotsCommand = new SlotsCommand(this);
            slots.setExecutor(slotsCommand);
            getServer().getPluginManager().registerEvents(slotsCommand, this);
            slots.setTabCompleter(slotsCommand);
        } else {
            getLogger().severe(Lang.t("La commande 'slots' manque dans plugin.yml !", "The 'slots' command is missing from plugin.yml!"));
        }

        PluginCommand seat = getCommand("seat");
        if (seat != null) {
            SeatCommand seatCommand = new SeatCommand();
            seat.setExecutor(seatCommand);
            seat.setTabCompleter(seatCommand);
        } else {
            getLogger().severe(Lang.t("La commande 'seat' manque dans plugin.yml !", "The 'seat' command is missing from plugin.yml!"));
        }

        getServer().getPluginManager().registerEvents(new JoinListener(this), this);
        ScreenCamera.register(this);   // /video watch, camera face a l'ecran

        // Les clics sur la barre arrivent en paquets INTERACT_ENTITY vises sur nos fake ids.
        // packetevents s'initialise tout seul (depend dure, charge avant nous), on pose juste
        // un listener.
        controlBarListener = PacketEvents.getAPI().getEventManager()
                .registerListener(new ControlBarListener(this), PacketListenerPriority.NORMAL);

        // Les joueurs bougent : on reevalue chaque seconde qui est a portee de l'ecran. Le
        // scheduler Bukkit annule la tache a onDisable.
        getServer().getScheduler().runTaskTimer(this, () -> {
            PlaybackSession session = getActiveSession();
            if (session != null) {
                session.refreshViewers(getServer().getOnlinePlayers());
            }
        }, 20L, 20L);

        registerVoicechat();

        daemon = new McmmDaemon(this);
        daemonMode = getConfig().getBoolean("c-daemon", false);
        if (daemonMode) {
            daemon.start();
        }
    }

    // On s'enregistre comme addon Simple Voice Chat si SVC est la. Aucune classe de SVC n'est
    // nommee ici : sans SVC, charger cette classe (le main du plugin) ne doit pas les chercher.
    // Tout passe par VoicechatHook, qui n'est charge que si le plugin voicechat est present.
    private void registerVoicechat() {
        if (getServer().getPluginManager().getPlugin("voicechat") != null) {
            voicechatHook = VoicechatHook.register();
        }
        if (voicechatHook == null) {
            getLogger().info(Lang.t("Simple Voice Chat absent : son des vidéos en pcm (sans mod) seulement.", "Simple Voice Chat not installed: video sound uses pcm (no mod) only."));
            return;
        }
        getLogger().info(Lang.t("Enregistré comme extension de Simple Voice Chat pour le son des vidéos.", "Registered as a Simple Voice Chat addon for video sound."));
    }

    // /vmc debug : volontairement pas dans config.yml, un CSV oublie grossit a chaque video.
    private volatile boolean debugTimings;

    public boolean isDebugTimings() {
        return debugTimings;
    }

    public void setDebugTimings(boolean on) {
        debugTimings = on;
    }

    public VoicechatHook getVoicechatHook() {       // null si SVC absent
        return voicechatHook;
    }

    // Resout le chemin mcmm : le mcmm-path configure s'il est defini ET utilisable, sinon le
    // binaire extrait du jar. Un chemin configure qui pointe dans le vide (genre un vieux
    // "./mcmm" d'une config d'avant) est ignore, pour qu'une config.yml perimee ne casse pas
    // la lecture. null si rien de dispo.
    public String resolveMcmmPath() {
        String configured = getConfig().getString("mcmm-path", "");
        if (configured != null && !configured.isBlank()) {
            java.io.File f = new java.io.File(configured);
            boolean looksLikePath = f.isAbsolute()
                    || configured.contains("/") || configured.contains("\\");
            if (!looksLikePath || f.exists()) {
                return configured; // un nom PATH nu, ou un chemin qui existe
            }
            getLogger().warning(Lang.t("Le mcmm-path configuré '", "The configured mcmm-path '") + configured
                    + Lang.t("' n'existe pas : utilisation du mcmm embarqué.", "' does not exist: using the bundled mcmm."));
        }
        return nativeInstaller != null && nativeInstaller.getMcmmPath() != null
                ? nativeInstaller.getMcmmPath().toString() : null;
    }

    // idem pour la palette : valeur configuree si elle existe, sinon celle du jar
    public String resolvePalettePath() {
        String configured = getConfig().getString("palette-path", "");
        if (configured != null && !configured.isBlank()) {
            if (new java.io.File(configured).exists()) {
                return configured;
            }
            getLogger().warning(Lang.t("Le palette-path configuré '", "The configured palette-path '") + configured
                    + Lang.t("' n'existe pas : utilisation de la palette embarquée.", "' does not exist: using the bundled palette."));
        }
        return nativeInstaller != null && nativeInstaller.getPalettePath() != null
                ? nativeInstaller.getPalettePath().toString() : null;
    }

    // Les clips de /photo vivent dans <dataFolder>/photo et sont supprimes a l'arret de la
    // session ; il n'en reste qu'apres un crash. Menage au demarrage, comme MediaCache.
    private void purgePhotoClips() {
        java.nio.file.Path dir = StillClip.directory(getDataFolder().toPath());
        if (!java.nio.file.Files.isDirectory(dir)) {
            return;
        }
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(dir)) {
            for (java.nio.file.Path file : files.toList()) {
                try {
                    java.nio.file.Files.deleteIfExists(file);
                } catch (java.io.IOException ignored) {
                    // pas grave : un fichier de plus, le prochain demarrage retentera
                }
            }
        } catch (java.io.IOException ignored) {
        }
    }

    public PostEffects getPostEffects() {
        return postEffects;
    }

    public PlaylistManager getPlaylist() {
        return playlist;
    }

    public YtDlpResolver getYtDlpResolver() {
        return ytDlpResolver;
    }

    public boolean isLive() {
        return liveStream != null;
    }

    public LiveStream getLiveStream() {
        return liveStream;
    }

    // Main thread. Remplace un direct en cours s'il y en a un.
    public void startLiveStream(LiveStream stream, String mediaUrl) throws java.io.IOException {
        stopLiveStream(null);
        stream.start(mediaUrl);
        liveStream = stream;
    }

    // Main thread. Coupe le decoupage, vide la file de tranches et arrete la lecture : une
    // tranche qui joue encore pointe un fichier qu'on vient d'effacer.
    public void stopLiveStream(String reason) {
        if (liveStream == null) {
            return;
        }
        LiveStream stream = liveStream;
        liveStream = null;              // avant le stop : le poll() ne doit pas se rappeler ici
        playlist.clear();
        PlaybackSession session = activeSession;
        if (session != null) {
            session.stop();
        }
        stream.stop();
        if (reason != null) {
            getLogger().info(Lang.t("Direct terminé : ", "Live stream ended: ") + reason);
        }
    }

    public MediaCache getMediaCache() {
        return mediaCache;
    }

    public ToolInstaller getTools() {
        return tools;
    }

    public McmmDaemon getDaemon() {
        return daemon;
    }

    public boolean isDaemonMode() {
        return daemonMode;
    }

    public void setDaemonMode(boolean on) {
        this.daemonMode = on;
        if (on) {
            PlaybackSession active = activeSession;
            if (active != null) {
                active.stop();
            }
            daemon.start();
        } else if (daemon != null) {
            daemon.stop();
        }
    }

    // snapshots des options config, pris au demarrage d'une lecture
    public SubtitleSettings buildSubtitleSettings() {
        return new SubtitleSettings(
                (float) getConfig().getDouble("subtitle-size", 1.0),
                getConfig().getDouble("subtitle-height", 0.45),
                getConfig().getDouble("subtitle-depth", 0.05));
    }

    public AudioSettings buildAudioSettings() {
        return new AudioSettings(
                getConfig().getBoolean("audio-enabled", true),
                // tools.ffmpeg() plutot que la config brute : c'est le binaire telecharge
                // quand il y en a un, et le chemin configure sinon. Tout ce qui lance ffmpeg
                // ou ffprobe (audio, sous-titres, /photo) passe par ce champ.
                tools.ffmpeg(),
                getConfig().getInt("audio-distance", 48),
                AudioMode.fromConfig(getConfig().getString("audio-mode", "mono")),
                getConfig().getInt("av-sync-delay-ms", 200),
                getConfig().getInt("audio-start-delay-ms", 1000),
                getConfig().getDouble("surround-rear-distance", 10.0),
                AudioBackend.fromConfig(getConfig().getString("audio-backend", "pcm")),
                Math.max(1, Math.min(PcmFeed.MAX_VOICES,
                        getConfig().getInt("pcm-voices", PcmFeed.DEFAULT_VOICES))),
                getConfig().getInt("pcm-av-sync-delay-ms", 50),
                Math.max(0.05, Math.min(8.0, getConfig().getDouble("pcm-gain", 1.0))));
    }

    public ResourcePackService getResourcePack() {
        return resourcePack;
    }

    public ExplainGraph getExplainGraph() {
        return explainGraph;
    }

    @Override
    public void onDisable() {
        // Unregister de packetevents en PREMIER : il nous survit, et un listener perime
        // garderait cette instance vivante sur un /reload tout en continuant a traiter les clics.
        if (controlBarListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(controlBarListener);
            controlBarListener = null;
        }
        if (daemon != null) {
            daemon.stop();
        }
        stopLiveStream(null);
        playlist.clear(); // rien ne doit redemarrer tout seul a l'arret
        PlaybackSession session = activeSession;
        if (session != null) {
            session.stop();
            // On attend la fin du thread de lecture pour qu'il n'envoie pas un paquet apres
            // la fermeture du class loader du plugin.
            session.join(2000);
        }
        activeSession = null;
        if (postEffects != null) {
            postEffects.clearAll(); // ce que destroy() n'aurait pas retire (viewer deja parti...)
        }
        if (mediaCache != null) {
            mediaCache.purgeAll(); // on ne laisse pas trainer les fichiers caches
        }
        if (explainGraph != null) {
            explainGraph.hideAll();
        }
        if (resourcePack != null) {
            resourcePack.disable();
        }
    }

    // Ce qui occupe l'ecran, ou null s'il est libre. Les TROIS commandes qui demarrent une
    // lecture doivent passer par la : un direct qui demarre n'a pas encore de session active
    // (sa premiere tranche n'existe pas), donc tester getActiveSession() seul laisse /photo et
    // /video play lui voler le slot -- et le direct reapparait tout seul une seconde apres
    // l'arret de l'autre, sur SON ancre.
    public String busyReason() {
        PlaybackSession active = getActiveSession();
        if (active != null) {
            return Lang.t("une lecture est déjà en cours (lancée par ", "a playback is already running (started by ") + active.getInitiatorName() + ")";
        }
        if (isLive()) {
            return Lang.t("un direct est en cours", "a live stream is running");
        }
        return null;
    }

    public PlaybackSession getActiveSession() {
        return activeSession;
    }

    public synchronized boolean trySetActiveSession(PlaybackSession session) {
        if (activeSession != null) {
            return false;
        }
        activeSession = session;
        return true;
    }

    // Appele par une session quand elle se termine (EOF, erreur, /video stop ou skip). La
    // playlist enchaine sur l'element suivant s'il y en a un : /video stop vide la file AVANT
    // d'arreter, donc un stop simple reste arrete.
    public synchronized void clearSession(PlaybackSession session) {
        if (activeSession == session) {
            activeSession = null;
            playlist.scheduleAdvance();
        }
    }
}
