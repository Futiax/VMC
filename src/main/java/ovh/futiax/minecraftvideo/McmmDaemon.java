package ovh.futiax.minecraftvideo;


import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.player.PlayerManager;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBundle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMapData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import io.netty.channel.Channel;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// Pont minimal et passif vers le demon C (mcmm --daemon).
//
// En mode demon, Java ne gere plus ni la geometrie de l'ecran, ni le diff des tuiles, ni la
// dette reseau (missed), ni l'horloge FPS, ni le seek/pause : il se contente d'envoyer les
// capteurs (positions, isWritable, commandes) sur le stdin de mcmm et d'executer les ordres
// de paquets recus sur son stdout.
public final class McmmDaemon {

    // Java -> C (stdin)
    private static final int EVT_JOIN     = 0x01;
    private static final int EVT_LEAVE    = 0x02;
    private static final int EVT_STATES   = 0x03;
    private static final int EVT_CMD      = 0x04;
    private static final int EVT_WRITABLE = 0x06;

    // C -> Java (stdout)
    private static final int OP_SPAWN_SCREEN  = 0x10;
    private static final int OP_TILES_BUNDLE  = 0x11;
    private static final int OP_DESTROY       = 0x12;
    private static final int OP_CHAT          = 0x15;
    private static final int OP_POSTEFFECT    = 0x16;
    private static final int OP_FRAME_STATS   = 0x17;
    private static final int OP_SESSION_START = 0x18;
    private static final int OP_SESSION_END   = 0x19;
    private static final int OP_TILES_PATCHES = 0x1A;   // rectangles changes (vmc patches on)

    private static final int MAX_PLAYERS  = 64;
    private static final int CONSOLE_SLOT = 0xFF;
    private static final int TILE_BYTES   = 128 * 128;
    private static final byte FLAG_INVISIBLE = 0x20;

    private final MinecraftVideoPlugin plugin;
    private final Object writeLock = new Object();

    private Process process;
    private DataOutputStream stdin;
    private BukkitTask stateTask;

    // Suivi de la session active en C pour /vmc debug (CSV)
    private DebugTimings timings;
    private volatile String lastRequestedSource = "";
    private volatile String activePlaySource = "";
    // Session C en cours (OP_SESSION_START .. OP_SESSION_END) et attente de sa fin dans stop().
    private volatile boolean sessionActive;
    private volatile java.util.concurrent.CountDownLatch sessionEndLatch;
    private volatile String activeRender = "normal";
    private volatile String activeWall = "wan";
    private volatile int activeW = 4;
    private volatile int activeH = 3;
    private volatile int activeFps = 10;
    private volatile long lastSendNanos;
    private volatile long lastBundleFinishNanos;

    // Table de correspondance Slot (0..63) <-> Joueur
    private final UUID[] slotToUuid = new UUID[MAX_PLAYERS];
    private final Map<UUID, Integer> uuidToSlot = new ConcurrentHashMap<>();

    public McmmDaemon(MinecraftVideoPlugin plugin) {
        this.plugin = plugin;
    }

    public synchronized boolean isRunning() {
        return process != null && process.isAlive();
    }

    // omp-wait-policy (config, /vmc omp) : comment les threads OpenMP de mcmm attendent entre deux
    // regions paralleles. passive (defaut, aussi si absent ou vide) = sommeil tout de suite ; default =
    // defaut libgomp (attente active un moment, puis sommeil) ; active = attente active. Mesure sur
    // N5105 : passive = -1,1 coeur machine, sortie identique (RAPPORT 2.7). Lu au demarrage de mcmm.
    // data-skip : off -> -1, sinon la tolerance en % (0 par defaut). Mal ecrit -> 0.
    static int dataSkip(org.bukkit.configuration.file.FileConfiguration config) {
        String v = config.getString("data-skip", "0");
        if (v == null || v.isBlank()) return 0;
        v = v.trim().toLowerCase(java.util.Locale.ROOT);
        if (v.equals("off") || v.equals("false") || v.equals("none")) return -1;
        try {
            return Math.max(0, Math.min(10000, Integer.parseInt(v)));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String ompPolicy(org.bukkit.configuration.file.FileConfiguration config) {
        String p = config.getString("omp-wait-policy", "passive");
        p = p == null || p.isBlank() ? "passive" : p.toLowerCase(java.util.Locale.ROOT);
        return p.equals("default") || p.equals("active") ? p : "passive";
    }

    static void applyOmpPolicy(org.bukkit.configuration.file.FileConfiguration config, ProcessBuilder pb) {
        String p = ompPolicy(config);
        if (!p.equals("default")) {
            pb.environment().put("OMP_WAIT_POLICY", p.toUpperCase(java.util.Locale.ROOT));
        }
    }

    // Demarre le demon C s'il ne tourne pas deja.
    public synchronized boolean start() {
        if (isRunning()) {
            return true;
        }
        String mcmmPath = plugin.resolveMcmmPath();
        String palettePath = plugin.resolvePalettePath();
        if (mcmmPath == null || palettePath == null) {
            plugin.getLogger().warning(Lang.t("[C-Daemon] mcmm ou palette introuvable, impossible de demarrer.", "[C-Daemon] mcmm or palette not found, cannot start."));
            return false;
        }

        try {
            java.util.List<String> cmd = new java.util.ArrayList<>(List.of(mcmmPath, "--daemon", "--palette", palettePath));
            String hw = plugin.getConfig().getString("ffmpeg-hwaccel", "none");
            if (hw != null && !hw.isBlank() && !hw.equalsIgnoreCase("none")) {
                cmd.add("--hwaccel");
                cmd.add(hw.toLowerCase(java.util.Locale.ROOT));
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            applyOmpPolicy(plugin.getConfig(), pb);
            process = pb.start();
        } catch (IOException e) {
            plugin.getLogger().warning(Lang.t("[C-Daemon] Echec du lancement de mcmm --daemon : ", "[C-Daemon] Failed to start mcmm --daemon: ") + e.getMessage());
            process = null;
            return false;
        }

        stdin = new DataOutputStream(new BufferedOutputStream(process.getOutputStream(), 8192));
        startStderrThread(process);
        startStdoutThread(process);

        // Synchronise les reglages courants de config.yml vers le demon C
        syncConfigToDaemon();

        // Enregistre les joueurs deja connectes
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            onPlayerJoin(player);
        }

        // Envoie la position des joueurs toutes les 5 ticks (4x/s)
        stateTask = plugin.getServer().getScheduler()
                .runTaskTimer(plugin, this::sendStatesTick, 5L, 5L);

        plugin.getLogger().info("[C-Daemon] Processus mcmm --daemon demarre (PID " + process.pid() + ").");
        return true;
    }

    void syncConfigToDaemon() {
        int w = plugin.getConfig().getInt("default-width", 4);
        int h = plugin.getConfig().getInt("default-height", 3);
        int fps = plugin.getConfig().getInt("default-fps", 10);
        String render = RenderMode.fromConfig(plugin.getConfig()).configName();
        String wall = RenderMode.DataWall.fromConfig(plugin.getConfig()).configName();
        sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "vmc size " + w + " " + h);
        sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "vmc fps " + fps);
        sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "vmc render " + render);
        sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "vmc data " + wall);
        sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "vmc qmin " + plugin.getConfig().getInt("data-qmin", 32));
        sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "vmc patches "
                + (plugin.getConfig().getBoolean("map-patches", true) ? "on" : "off"));
        int skip = dataSkip(plugin.getConfig());
        sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "vmc skip " + (skip < 0 ? "off" : Integer.toString(skip))
                + " " + Math.max(1, plugin.getConfig().getInt("data-refresh-frames", 40)));
    }

    // Arret du demon. Si une video tourne, on la fait d'abord arreter par le C : il renvoie alors
    // la destruction de l'ecran (OP_DESTROY) puis OP_SESSION_END, que le thread stdout relaie aux
    // joueurs. Tuer le process directement laissait l'ecran fantome chez les clients (et un
    // nouvel ecran pose au meme endroit se battait avec lui : tuiles figees en damier).
    // L'attente se fait HORS du verrou : le thread stdout prend ce verrou (closeTimings,
    // logDaemonTimings) et doit pouvoir avancer jusqu'a OP_SESSION_END.
    public void stop() {
        if (sessionActive && isRunning()) {
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            sessionEndLatch = latch;
            sendCmdPacket(CONSOLE_SLOT, 0, 0, 0, 0, 0f, "video stop");
            try {
                latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        stopNow();
    }

    private synchronized void stopNow() {
        closeTimings();
        if (stateTask != null) {
            stateTask.cancel();
            stateTask = null;
        }
        if (stdin != null) {
            try {
                stdin.close();
            } catch (IOException ignored) {
            }
            stdin = null;
        }
        if (process != null) {
            process.destroyForcibly();
            process = null;
        }
        uuidToSlot.clear();
        for (int i = 0; i < MAX_PLAYERS; i++) {
            slotToUuid[i] = null;
        }
        plugin.getPostEffects().clearAll();
    }

    // Alloue un slot 0..63 au joueur et notifie le C.
    public void onPlayerJoin(Player player) {
        if (!isRunning()) return;
        int slot = allocateSlot(player.getUniqueId());
        if (slot < 0) return;

        byte[] nameBytes = player.getName().getBytes(StandardCharsets.UTF_8);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(3 + nameBytes.length);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(slot);
            out.writeShort(nameBytes.length);
            out.write(nameBytes);
            sendPacket(EVT_JOIN, bos.toByteArray());
        } catch (IOException ignored) {
        }
    }

    public void onPlayerQuit(Player player) {
        Integer slot = uuidToSlot.remove(player.getUniqueId());
        if (slot == null) return;
        synchronized (this) {
            slotToUuid[slot] = null;
        }
        if (!isRunning()) return;
        sendPacket(EVT_LEAVE, new byte[] { slot.byteValue() });
    }

    // Transmet une commande (/video ou /vmc) directement au demon C.
    // Si c'est un "/video play <url>" cachable (YouTube / HTTP), MediaCache la resout d'abord
    // en tache de fond en fichier local avant d'envoyer la commande au C.
    public void forwardCommand(CommandSender sender, String rootCmd, String[] args) {
        if (!isRunning() && !start()) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Le daemon C n'a pas pu démarrer.", "[MinecraftVideo] The C daemon could not start."));
            return;
        }

        int slot = CONSOLE_SLOT;
        int worldHash = 0;
        double x = 0, y = 0, z = 0;
        float yaw = 0f;
        // joueur direct ou /execute as <joueur> run ...
        Player player = PlayOrigin.playerOf(sender);
        Location loc = player != null ? player.getLocation() : null;
        if (player != null) {
            slot = allocateSlot(player.getUniqueId());
            if (slot < 0) {
                sender.sendMessage(Lang.t("[MinecraftVideo] Trop de joueurs pour le daemon C.", "[MinecraftVideo] Too many players for the C daemon."));
                return;
            }
        }
        // /video play : ecran devant le joueur, ou a "at <x> <y> <z> [yaw]" (console, command
        // block). Le C accepte le slot console des qu'une position (monde != 0) est fournie.
        if (rootCmd.equalsIgnoreCase("video") && args.length >= 2
                && args[0].equalsIgnoreCase("play")) {
            try {
                PlayOrigin origin = PlayOrigin.resolve(sender, args);
                loc = origin.anchor;
                args = origin.args;
            } catch (IllegalArgumentException e) {
                sender.sendMessage("[MinecraftVideo] " + e.getMessage());
                return;
            }
        }
        if (loc != null) {
            worldHash = loc.getWorld() != null ? loc.getWorld().getUID().hashCode() : 0;
            x = loc.getX();
            y = loc.getY();
            z = loc.getZ();
            yaw = loc.getYaw();
        }

        // Si /video play <url> vise une URL distante / YouTube, on utilise MediaCache en async
        if (rootCmd.equalsIgnoreCase("video") && args.length >= 2
                && args[0].equalsIgnoreCase("play")) {
            String rawSource = VideoCommand.stripSurroundingQuotes(args[1]);
            lastRequestedSource = rawSource;
            if (plugin.getMediaCache().isCacheable(rawSource)) {
                sender.sendMessage(Lang.t("[MinecraftVideo] [Daemon C] Récupération de la source distante...", "[MinecraftVideo] [C daemon] Fetching the remote source..."));
                final int fSlot = slot;
                final int fWorld = worldHash;
                final double fx = x, fy = y, fz = z;
                final float fYaw = yaw;
                final String[] copyArgs = args.clone();
                plugin.getMediaCache().reference(rawSource);
                plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                    try {
                        String localPath = plugin.getMediaCache().acquire(rawSource, () -> !isRunning());
                        copyArgs[1] = "\"" + localPath + "\"";
                        sendCmdPacket(fSlot, fWorld, fx, fy, fz, fYaw, buildCmdLine(rootCmd, copyArgs));
                    } catch (IOException e) {
                        plugin.getMediaCache().release(rawSource);
                        sender.sendMessage(Lang.t("[MinecraftVideo] Téléchargement échoué : ", "[MinecraftVideo] Download failed: ") + e.getMessage());
                    }
                });
                return;
            }
        }

        sendCmdPacket(slot, worldHash, x, y, z, yaw, buildCmdLine(rootCmd, args));
    }

    private static String buildCmdLine(String root, String[] args) {
        if (args.length == 0) {
            return root;
        }
        StringBuilder sb = new StringBuilder(root);
        for (String a : args) {
            sb.append(' ');
            if (a.indexOf(' ') >= 0 && !a.startsWith("\"")) {
                sb.append('"').append(a).append('"');
            } else {
                sb.append(a);
            }
        }
        return sb.toString();
    }

    private void sendCmdPacket(int slot, int worldHash, double x, double y, double z,
                               float yaw, String cmdLine) {
        byte[] cmdBytes = cmdLine.getBytes(StandardCharsets.UTF_8);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(35 + cmdBytes.length);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(slot);
            out.writeInt(worldHash);
            out.writeDouble(x);
            out.writeDouble(y);
            out.writeDouble(z);
            out.writeFloat(yaw);
            out.writeShort(cmdBytes.length);
            out.write(cmdBytes);
            sendPacket(EVT_CMD, bos.toByteArray());
        } catch (IOException ignored) {
        }
    }

    private void sendStatesTick() {
        if (!isRunning()) return;
        var online = plugin.getServer().getOnlinePlayers();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1 + online.size() * 34);
            DataOutputStream out = new DataOutputStream(bos);
            int count = 0;
            ByteArrayOutputStream entries = new ByteArrayOutputStream(online.size() * 34);
            DataOutputStream eOut = new DataOutputStream(entries);

            for (Player p : online) {
                int slot = allocateSlot(p.getUniqueId());
                if (slot < 0) continue;
                Location loc = p.getLocation();
                int worldHash = loc.getWorld() != null ? loc.getWorld().getUID().hashCode() : 0;
                // Le test isWritable se fait uniquement dans OP_TILES_BUNDLE juste AVANT d'ecrire
                // une frame (comme VirtualScreen), jamais en plein milieu d'un flush sur un timer.
                eOut.writeByte(slot);
                eOut.writeInt(worldHash);
                eOut.writeByte(1);
                eOut.writeDouble(loc.getX());
                eOut.writeDouble(loc.getY());
                eOut.writeDouble(loc.getZ());
                eOut.writeFloat(loc.getYaw());
                count++;
            }
            out.writeByte(count);
            out.write(entries.toByteArray());
            sendPacket(EVT_STATES, bos.toByteArray());
        } catch (IOException ignored) {
        }
    }

    private static boolean isWritable(Player viewer) {
        Object channel = PacketEvents.getAPI().getPlayerManager().getChannel(viewer);
        return !(channel instanceof Channel netty) || netty.isWritable();
    }

    private synchronized int allocateSlot(UUID uuid) {
        Integer existing = uuidToSlot.get(uuid);
        if (existing != null) {
            return existing;
        }
        for (int i = 0; i < MAX_PLAYERS; i++) {
            if (slotToUuid[i] == null) {
                slotToUuid[i] = uuid;
                uuidToSlot.put(uuid, i);
                return i;
            }
        }
        return -1;
    }

    private Player playerAtSlot(int slot) {
        if (slot < 0 || slot >= MAX_PLAYERS) return null;
        UUID uuid = slotToUuid[slot];
        return uuid != null ? plugin.getServer().getPlayer(uuid) : null;
    }

    private void sendPacket(int opcode, byte[] payload) {
        synchronized (writeLock) {
            if (stdin == null) return;
            try {
                stdin.writeByte(opcode);
                stdin.writeInt(payload.length);
                stdin.write(payload);
                stdin.flush();
            } catch (IOException e) {
                // Le process C s'est arrete
            }
        }
    }

    private void startStderrThread(Process proc) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    plugin.getLogger().info("[mcmm] " + line);
                }
            } catch (IOException ignored) {
            }
        }, "MinecraftVideo-daemon-stderr");
        t.setDaemon(true);
        t.start();
    }

    private void startStdoutThread(Process proc) {
        Thread t = new Thread(() -> {
            DataInputStream in = new DataInputStream(proc.getInputStream());
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    int opcode = in.readUnsignedByte();
                    int len = in.readInt();
                    handleDaemonInstruction(opcode, len, in);
                }
            } catch (EOFException ignored) {
                plugin.getLogger().info("[C-Daemon] Flux stdout ferme.");
            } catch (IOException e) {
                if (isRunning()) {
                    plugin.getLogger().warning(Lang.t("[C-Daemon] Erreur lecture stdout : ", "[C-Daemon] stdout read error: ") + e.getMessage());
                }
            }
        }, "MinecraftVideo-daemon-stdout");
        t.setDaemon(true);
        t.start();
    }

    // Derniere version entiere de chaque tuile (id de map -> pixels), pour /vmc snapshot en patchs.
    private final java.util.Map<Integer, byte[]> fullTiles = new java.util.concurrent.ConcurrentHashMap<>();

    // Ecrit les paquets map dans UN bundle par viewer du masque (cf VirtualScreen.sendBundle).
    private void sendBundleToViewers(long viewerMask, List<WrapperPlayServerMapData> packets) {
        long sendStart = System.nanoTime();
        PlayerManager players = PacketEvents.getAPI().getPlayerManager();
        for (int s = 0; s < MAX_PLAYERS; s++) {
            if ((viewerMask & (1L << s)) == 0) continue;
            Player viewer = playerAtSlot(s);
            if (viewer == null || !viewer.isOnline()) continue;
            // On teste isWritable AVANT d'ecrire la frame (50 ms apres la frame precedente,
            // exactement comme VirtualScreen), jamais juste apres avoir mis 160 Ko dans le
            // buffer Netty (dont le high-water mark par defaut est de 64 Ko).
            if (!isWritable(viewer)) {
                sendPacket(EVT_WRITABLE, new byte[] { (byte) s, 0 });
                continue;
            }
            players.writePacket(viewer, new WrapperPlayServerBundle());
            for (WrapperPlayServerMapData pkt : packets) {
                players.writePacket(viewer, pkt);
            }
            players.sendPacket(viewer, new WrapperPlayServerBundle());
        }
        long endNanos = System.nanoTime();
        lastBundleFinishNanos = endNanos;
        lastSendNanos += endNanos - sendStart;
    }

    private void handleDaemonInstruction(int opcode, int len, DataInputStream in) throws IOException {
        switch (opcode) {
            case OP_SPAWN_SCREEN -> {
                int slot = in.readUnsignedByte();
                float frameYaw = in.readFloat();
                int dirData = in.readInt();
                int count = in.readUnsignedShort();
                Player viewer = playerAtSlot(slot);
                PlayerManager players = PacketEvents.getAPI().getPlayerManager();
                int[] spawnedMaps = new int[count];
                double[][] centers = new double[count][];
                for (int i = 0; i < count; i++) {
                    int entityId = in.readInt();
                    int mapId = in.readInt();
                    spawnedMaps[i] = mapId;
                    double x = in.readDouble();
                    double y = in.readDouble();
                    double z = in.readDouble();
                    centers[i] = new double[] { x, y, z };
                    if (viewer != null && viewer.isOnline()) {
                        WrapperPlayServerSpawnEntity spawn = new WrapperPlayServerSpawnEntity(
                                entityId, Optional.of(UUID.randomUUID()),
                                EntityTypes.GLOW_ITEM_FRAME,
                                new Vector3d(x, y, z),
                                0f, frameYaw, frameYaw, dirData, Optional.empty());
                        players.sendPacket(viewer, spawn);

                        ItemStack map = ItemStack.builder()
                                .type(ItemTypes.FILLED_MAP)
                                .amount(1)
                                .component(ComponentTypes.MAP_ID, mapId)
                                .build();
                        List<EntityData<?>> data = new ArrayList<>(2);
                        data.add(new EntityData<>(MetadataIndices.ENTITY_FLAGS,
                                EntityDataTypes.BYTE, FLAG_INVISIBLE));
                        data.add(new EntityData<>(MetadataIndices.ITEM_FRAME_ITEM,
                                EntityDataTypes.ITEMSTACK, map));
                        players.sendPacket(viewer, new WrapperPlayServerEntityMetadata(entityId, data));
                    }
                }
                // /vmc snapshot : l'ordre des tuiles (le meme ecran est respawne pour chaque viewer)
                int cols = activeW * activeH == count ? activeW : count == 15 ? 5 : count == 8 ? 4 : count;
                FrameSnapshot.setScreenIfNew(spawnedMaps, cols, count / Math.max(cols, 1));
                if (viewer != null) {   // /video watch : meme geometrie pour chaque viewer
                    ScreenCamera.setScreen(viewer.getWorld(), centers, frameYaw,
                            ScreenCamera.distanceFor(plugin.getConfig(), cols, count / Math.max(cols, 1)));
                }
            }
            case OP_TILES_BUNDLE -> {
                long viewerMask = in.readLong();
                int count = in.readUnsignedShort();
                List<WrapperPlayServerMapData> packets = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    int mapId = in.readInt();
                    byte[] pixels = new byte[TILE_BYTES];
                    in.readFully(pixels);
                    fullTiles.put(mapId, pixels);
                    FrameSnapshot.tile(mapId, pixels);            // par reference, /vmc snapshot
                    packets.add(new WrapperPlayServerMapData(
                            mapId, (byte) 0, false, true, Collections.emptyList(),
                            128, 128, 0, 0, pixels));
                }
                FrameSnapshot.frameDone();
                sendBundleToViewers(viewerMask, packets);
            }
            // Comme TILES_BUNDLE, mais seul le rectangle qui a change de chaque tuile (x, y, w, h) : le
            // paquet map vanilla porte un rectangle. La tuile entiere est reconstruite ici pour
            // /vmc snapshot (fullTiles, mis a jour par les deux opcodes).
            case OP_TILES_PATCHES -> {
                long viewerMask = in.readLong();
                int count = in.readUnsignedShort();
                List<WrapperPlayServerMapData> packets = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    int mapId = in.readInt();
                    int x = in.readUnsignedByte(), y = in.readUnsignedByte();
                    int w = in.readUnsignedByte() + 1, h = in.readUnsignedByte() + 1;
                    byte[] data = new byte[w * h];
                    in.readFully(data);
                    byte[] full = fullTiles.get(mapId);
                    if (full != null) {
                        full = full.clone();                      // FrameSnapshot garde la reference
                        for (int r = 0; r < h; r++) {
                            System.arraycopy(data, r * w, full, (y + r) * 128 + x, w);
                        }
                        fullTiles.put(mapId, full);
                        FrameSnapshot.tile(mapId, full);
                    }
                    packets.add(new WrapperPlayServerMapData(
                            mapId, (byte) 0, false, true, Collections.emptyList(),
                            w, h, x, y, data));
                }
                FrameSnapshot.frameDone();
                sendBundleToViewers(viewerMask, packets);
            }
            case OP_SESSION_START -> {
                sessionActive = true;
                closeTimings();
                activeW = in.readUnsignedShort();
                activeH = in.readUnsignedShort();
                activeFps = in.readUnsignedShort();
                int rmode = in.readUnsignedByte();
                int wall = in.readUnsignedByte();
                int slen = in.readUnsignedShort();
                byte[] sbytes = new byte[slen];
                in.readFully(sbytes);
                activePlaySource = new String(sbytes, StandardCharsets.UTF_8);
                activeRender = switch (rmode) {
                    case 1 -> "dither";
                    case 2 -> "strict";
                    case 3 -> "data";
                    default -> "normal";
                };
                activeWall = wall == 1 ? "lan" : "wan";
                lastSendNanos = 0;
                timings = new DebugTimings();
            }
            case OP_SESSION_END -> {
                sessionActive = false;
                ScreenCamera.clearScreen();
                java.util.concurrent.CountDownLatch latch = sessionEndLatch;
                if (latch != null) {
                    latch.countDown();   // avant closeTimings() : stop() attend peut-etre
                }
                closeTimings();
            }
            case OP_FRAME_STATS -> {
                int[] pkt = new int[20];
                for (int i = 0; i < 20; i++) {
                    pkt[i] = in.readInt();
                }
                long sendNanos = lastSendNanos;
                lastSendNanos = 0;
                logDaemonTimings(pkt, sendNanos);
            }
            case OP_DESTROY -> {
                long viewerMask = in.readLong();
                int count = in.readUnsignedShort();
                int[] ids = new int[count];
                for (int i = 0; i < count; i++) {
                    ids[i] = in.readInt();
                }
                PlayerManager players = PacketEvents.getAPI().getPlayerManager();
                for (int s = 0; s < MAX_PLAYERS; s++) {
                    if ((viewerMask & (1L << s)) == 0) continue;
                    Player viewer = playerAtSlot(s);
                    if (viewer != null && viewer.isOnline()) {
                        players.sendPacket(viewer, new WrapperPlayServerDestroyEntities(ids.clone()));
                    }
                }
            }
            case OP_CHAT -> {
                int slot = in.readUnsignedByte();
                int mlen = in.readUnsignedShort();
                byte[] bytes = new byte[mlen];
                in.readFully(bytes);
                String msg = DaemonText.translate(new String(bytes, StandardCharsets.UTF_8));
                if (slot == CONSOLE_SLOT) {
                    plugin.getLogger().info(msg);
                } else {
                    Player p = playerAtSlot(slot);
                    if (p != null && p.isOnline()) {
                        p.sendMessage(msg);
                    }
                }
            }
            case OP_POSTEFFECT -> {
                int slot = in.readUnsignedByte();
                int enable = in.readUnsignedByte();
                int elen = in.readUnsignedShort();
                byte[] bytes = new byte[elen];
                in.readFully(bytes);
                String effect = new String(bytes, StandardCharsets.UTF_8);
                Player p = playerAtSlot(slot);
                if (p != null && p.isOnline()) {
                    if (enable != 0) {
                        plugin.getPostEffects().apply(p, effect);
                    } else {
                        plugin.getPostEffects().clear(p);
                    }
                }
            }
            default -> {
                // Opcode inconnu : on consomme le payload pour garder le flux aligne
                in.skipBytes(len);
            }
        }
    }

    private synchronized void logDaemonTimings(int[] pkt, long sendNanos) {
        if (timings == null) {
            timings = new DebugTimings();
        }
        if (plugin.isDebugTimings() && !timings.isWriting()) {
            java.nio.file.Path file = DebugTimings.newFile(plugin.getDataFolder().toPath());
            String meta = DebugTimings.formatMeta(activePlaySource, lastRequestedSource, true,
                    activeRender, activeWall, activeW, activeH, activeFps);
            try {
                timings.startWriting(file, meta);
                plugin.getLogger().info(Lang.t("[C-Daemon] Mesures de debug : écriture de ", "[C-Daemon] Debug timings: writing ") + file);
            } catch (IOException e) {
                plugin.getLogger().warning(Lang.t("[C-Daemon] Mesures de debug : impossible d'écrire ", "[C-Daemon] Debug timings: cannot write ") + file + " (" + e + ")");
                plugin.setDebugTimings(false);
            }
        } else if (!plugin.isDebugTimings()) {
            timings.close();
        }
        timings.rowDaemon(process, pkt, sendNanos);
    }

    private synchronized void closeTimings() {
        if (timings != null) {
            timings.close();
            timings = null;
        }
    }
}
