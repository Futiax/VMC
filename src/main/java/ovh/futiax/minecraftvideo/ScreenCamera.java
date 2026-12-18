package ovh.futiax.minecraftvideo;


import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCamera;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// Camera verrouillee face a l'ecran (idee reprise de MakiScreen, FilmSpectatorCamera), mais en
// PAQUETS SEULS, comme le reste de l'ecran : un text display vide (fake, id >= FAKE_ID_BASE) est
// spawne chez le seul joueur concerne, a la distance de lecture, centre sur l'ecran et tourne
// vers lui, puis un paquet "set camera" met la vue du client dessus. Rien n'est ecrit dans le
// monde ni sur le joueur : ni mode spectateur, ni teleportation, ni donnee a restaurer. Un crash
// ou une deconnexion ne laisse rien derriere (le client reprend sa propre vue en se reconnectant).
//
// Pourquoi : le mur data n'est lu qu'entier a l'ecran, centre, avec des symboles de >= ~2 px,
// soit une plage etroite (LAN : 2,1 a 3,1 blocs en FOV 70). Une camera fixe tient cette distance
// et ce cadrage, et coupe les variations de FOV du sprint et des effets (le client n'applique le
// modificateur de FOV que quand la camera est le joueur lui-meme).
//
// Sortie : sneak, /video watch off, fin de la video, changement de monde, teleportation,
// deconnexion. Le joueur garde son corps cote serveur (il peut encore bouger, la vue reste fixe).
public final class ScreenCamera implements Listener {

    // Surface des maps : l'item frame est collee au fond de son bloc, a 1/16 du bord.
    private static final double SURFACE_FROM_CENTER = 0.5 - 1.0 / 16.0;
    // Au dela, le client n'a peut-etre pas le chunk de la camera (et ne voit pas le mur).
    private static final double MAX_WATCH_DISTANCE = 64;
    // Un /video play qui n'aboutit pas ne doit pas verrouiller la video suivante, bien plus tard.
    private static final long PENDING_TTL_MS = 120_000;

    // Plage d'ids A PART : le daemon C alloue les frames de l'ecran depuis 2 000 000 000
    // (DAEMON_FAKE_ID_BASE) avec son propre compteur, que VirtualScreen.nextEntityId() ignore. Partager
    // la base y donnait a la camera l'id de la tuile 0 : le client remplacait la tuile haut-gauche
    // par la camera (un trou d'une map, mesure en jeu). Vanilla n'atteint jamais 1,9 milliard.
    private static final java.util.concurrent.atomic.AtomicInteger CAMERA_IDS =
            new java.util.concurrent.atomic.AtomicInteger(1_900_000_000);

    private record Geometry(UUID world, double x, double y, double z, float yaw) {}

    // /seat : le corps du joueur est pose (en spectateur) un peu DERRIERE la camera, hors champ,
    // pour que le client ait le chunk et que les corps des autres ne masquent pas l'ecran.
    private static final double SEAT_BEHIND_CAMERA = 1.5;
    private static final double EYE_HEIGHT = 1.62;
    // delai avant de poser la camera : laisser le client recevoir les chunks (et le respawn s'il
    // a change de monde, qui efface les entites deja recues)
    private static final long SEAT_ATTACH_DELAY_TICKS = 10;

    private record Seat(org.bukkit.GameMode mode, Location back) {}

    private static volatile Geometry geometry;          // null = pas d'ecran
    private static final Map<UUID, Seat> seats = new ConcurrentHashMap<>();          // joueur -> etat a rendre
    private static final java.util.Set<UUID> selfTeleport = ConcurrentHashMap.newKeySet();
    private static org.bukkit.plugin.Plugin host;
    private static final Map<UUID, Integer> watching = new ConcurrentHashMap<>();  // joueur -> id camera
    private static final Map<UUID, Long> pending = new ConcurrentHashMap<>();       // joueur -> echeance

    private ScreenCamera() {
    }

    static void register(org.bukkit.plugin.Plugin plugin) {
        host = plugin;
        Bukkit.getPluginManager().registerEvents(new ScreenCamera(), plugin);
    }

    // Vaut pour quel rendu (config screen-camera) : data (defaut), always, off.
    static boolean autoFor(org.bukkit.configuration.file.FileConfiguration config) {
        String mode = config.getString("screen-camera", "data");
        mode = mode == null ? "data" : mode.toLowerCase(java.util.Locale.ROOT);
        return switch (mode) {
            case "always", "on", "true" -> true;
            case "off", "false", "none" -> false;
            default -> RenderMode.fromConfig(config) == RenderMode.DATA;
        };
    }

    // Distance de lecture pour l'ecran courant (meme regle que la pose de l'ecran).
    static double distanceFor(org.bukkit.configuration.file.FileConfiguration config, int w, int h) {
        if (RenderMode.fromConfig(config) == RenderMode.DATA) {
            RenderMode.DataWall wall = RenderMode.DataWall.parse(config.getString("data-wall", "wan"));
            if (wall != null) {
                return wall.distance();
            }
        }
        return VirtualScreen.viewDistance(w, h);
    }

    // Un ecran (re)apparait. tileCenters = centres des blocs des frames, frameYaw = yaw des frames
    // (SUD=0, OUEST=90, NORD=180, EST=270), distance = oeil -> surface des maps. N'importe quel
    // thread ; idempotent (le daemon respawne le meme ecran pour chaque viewer).
    static void setScreen(World world, double[][] tileCenters, float frameYaw, double distance) {
        if (world == null || tileCenters.length == 0) {
            return;
        }
        double cx = 0, cy = 0, cz = 0;
        for (double[] c : tileCenters) {
            cx += c[0];
            cy += c[1];
            cz += c[2];
        }
        cx /= tileCenters.length;
        cy /= tileCenters.length;
        cz /= tileCenters.length;
        // vecteur ecran -> public, depuis le yaw des frames (yaw MC : 0 = +Z, 90 = -X)
        double rad = Math.toRadians(frameYaw);
        double ox = Math.rint(-Math.sin(rad));
        double oz = Math.rint(Math.cos(rad));
        double sx = cx - ox * SURFACE_FROM_CENTER;
        double sz = cz - oz * SURFACE_FROM_CENTER;
        Geometry g = new Geometry(world.getUID(), sx + ox * distance, cy, sz + oz * distance,
                (frameYaw + 180f) % 360f);
        Geometry old = geometry;
        if (g.equals(old)) {
            return;
        }
        geometry = g;
        // nouvel ecran (ou ecran deplace) : ceux qui regardaient suivent, les attentes s'appliquent
        for (UUID id : watching.keySet()) {
            if (seats.containsKey(id)) {
                continue;               // replace (corps + camera) juste en dessous
            }
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                attach(p, g);
            }
        }
        // les joueurs assis suivent l'ecran (nouvelle place, nouvelle camera)
        for (UUID id : seats.keySet()) {
            onMain(() -> {
                Player p = Bukkit.getPlayer(id);
                if (p != null && seats.containsKey(id)) {
                    seat(p);
                }
            });
        }
        long now = System.currentTimeMillis();
        pending.forEach((id, deadline) -> {
            pending.remove(id);
            Player p = Bukkit.getPlayer(id);
            if (deadline >= now && p != null) {
                attach(p, g);
            }
        });
    }

    // Fin de la video : tout le monde reprend sa vue.
    static void clearScreen() {
        geometry = null;
        for (UUID id : watching.keySet()) {
            release(id);
        }
        for (UUID id : seats.keySet()) {
            unseat(id);
        }
    }

    // /seat : spectateur, place derriere la camera, vue verrouillee face a l'ecran. L'ancien mode
    // de jeu et l'ancienne position sont rendus a la sortie (sneak, /seat off, fin de video,
    // deconnexion). Thread principal. null = ok, sinon message d'erreur.
    static String seat(Player player) {
        Geometry g = geometry;
        if (g == null) {
            return Lang.t("Aucun écran n'est affiché.", "No screen is shown.");
        }
        World world = Bukkit.getWorld(g.world());
        if (world == null) {
            return Lang.t("Le monde de l'écran n'est pas chargé.", "The screen's world is not loaded.");
        }
        UUID id = player.getUniqueId();
        seats.putIfAbsent(id, new Seat(player.getGameMode(), player.getLocation()));
        // vecteur ecran -> public depuis le yaw de la camera (qui regarde l'ecran)
        double rad = Math.toRadians(g.yaw());
        double ox = Math.rint(Math.sin(rad));
        double oz = Math.rint(-Math.cos(rad));
        Location place = new Location(world, g.x() + ox * SEAT_BEHIND_CAMERA, g.y() - EYE_HEIGHT,
                g.z() + oz * SEAT_BEHIND_CAMERA, g.yaw(), 0f);
        selfTeleport.add(id);
        try {
            player.setGameMode(org.bukkit.GameMode.SPECTATOR);
            player.teleport(place);
        } finally {
            selfTeleport.remove(id);
        }
        Bukkit.getScheduler().runTaskLater(host, () -> {
            Geometry now = geometry;
            if (!player.isOnline() || !seats.containsKey(id) || now == null) {
                return;
            }
            attach(player, now);
            if (!watching.containsKey(id)) {
                unseat(id);
            }
        }, SEAT_ATTACH_DELAY_TICKS);
        return null;
    }

    static boolean isSeated(Player player) {
        return seats.containsKey(player.getUniqueId());
    }

    // rend le mode de jeu et la position d'avant /seat (n'importe quel thread)
    private static boolean unseat(UUID id) {
        Seat seat = seats.remove(id);
        if (seat == null) {
            return false;
        }
        release(id);
        onMain(() -> {
            Player p = Bukkit.getPlayer(id);
            if (p == null) {
                return;
            }
            restore(p, seat);
        });
        return true;
    }

    private static void restore(Player p, Seat seat) {
        selfTeleport.add(p.getUniqueId());
        try {
            p.setGameMode(seat.mode());
            if (seat.back().getWorld() != null) {
                p.teleport(seat.back());
            }
        } finally {
            selfTeleport.remove(p.getUniqueId());
        }
    }

    private static void onMain(Runnable r) {
        if (Bukkit.isPrimaryThread()) {
            r.run();
        } else if (host != null && host.isEnabled()) {
            Bukkit.getScheduler().runTask(host, r);
        }
    }

    // Le joueur sera verrouille sur le prochain ecran qui apparait (son /video play).
    static void watchNext(Player player) {
        pending.put(player.getUniqueId(), System.currentTimeMillis() + PENDING_TTL_MS);
    }

    // /video watch : null = message d'erreur a afficher, sinon ok.
    static String watch(Player player) {
        Geometry g = geometry;
        if (g == null) {
            return Lang.t("Aucun écran n'est affiché.", "No screen is shown.");
        }
        attach(player, g);
        return watching.containsKey(player.getUniqueId()) ? null
                : Lang.t("Trop loin de l'écran (ou dans un autre monde).", "Too far from the screen (or in another world).");
    }

    static boolean hasScreen() {
        return geometry != null;
    }

    static boolean isWatching(Player player) {
        return watching.containsKey(player.getUniqueId());
    }

    static boolean unwatch(Player player) {
        pending.remove(player.getUniqueId());
        boolean seated = unseat(player.getUniqueId());
        return release(player.getUniqueId()) || seated;
    }

    private static void attach(Player player, Geometry g) {
        if (!player.isOnline()) {
            return;
        }
        Location loc = player.getLocation();
        if (loc.getWorld() == null || !loc.getWorld().getUID().equals(g.world())) {
            return;
        }
        double dx = loc.getX() - g.x(), dy = loc.getY() - g.y(), dz = loc.getZ() - g.z();
        if (dx * dx + dy * dy + dz * dz > MAX_WATCH_DISTANCE * MAX_WATCH_DISTANCE) {
            return;
        }
        Integer old = watching.get(player.getUniqueId());
        int id = CAMERA_IDS.getAndIncrement();
        var pm = PacketEvents.getAPI().getPlayerManager();
        // Text display sans texte : invisible, hauteur des yeux 0 -> l'oeil est a sa position.
        pm.sendPacket(player, new WrapperPlayServerSpawnEntity(id, Optional.of(UUID.randomUUID()),
                EntityTypes.TEXT_DISPLAY, new Vector3d(g.x(), g.y(), g.z()), 0f, g.yaw(), g.yaw(), 0,
                Optional.empty()));
        pm.sendPacket(player, new WrapperPlayServerCamera(id));
        watching.put(player.getUniqueId(), id);
        if (old != null) {
            pm.sendPacket(player, new WrapperPlayServerDestroyEntities(old));
        } else {
            player.sendActionBar(net.kyori.adventure.text.Component.text(Lang.t("Caméra fixée sur l'écran - accroupis-toi pour sortir", "Camera locked on the screen - sneak to leave")));
        }
    }

    private static boolean release(UUID playerId) {
        Integer id = watching.remove(playerId);
        if (id == null) {
            return false;
        }
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            var pm = PacketEvents.getAPI().getPlayerManager();
            pm.sendPacket(player, new WrapperPlayServerCamera(player.getEntityId()));
            pm.sendPacket(player, new WrapperPlayServerDestroyEntities(id));
        }
        return true;
    }

    @EventHandler
    public void onSneak(PlayerToggleSneakEvent event) {
        if (event.isSneaking()) {
            unwatch(event.getPlayer());
        }
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent event) {
        if (selfTeleport.contains(event.getPlayer().getUniqueId())) {
            return;
        }
        unwatch(event.getPlayer());
    }

    @EventHandler
    public void onWorld(PlayerChangedWorldEvent event) {
        if (selfTeleport.contains(event.getPlayer().getUniqueId())) {
            return;
        }
        unwatch(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        pending.remove(event.getPlayer().getUniqueId());
        watching.remove(event.getPlayer().getUniqueId());   // plus de client a qui rien envoyer
        Seat seat = seats.remove(event.getPlayer().getUniqueId());
        if (seat != null) {
            restore(event.getPlayer(), seat);   // sauve avant l'ecriture du playerdata
        }
    }
}
