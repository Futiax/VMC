package ovh.futiax.minecraftvideo.explain;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import ovh.futiax.minecraftvideo.Lang;
import ovh.futiax.minecraftvideo.explain.ExplainFlows.Branch;
import ovh.futiax.minecraftvideo.explain.ExplainFlows.Edge;
import ovh.futiax.minecraftvideo.explain.ExplainFlows.Flow;
import ovh.futiax.minecraftvideo.explain.ExplainFlows.Node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// /vmc explain : un grand schema en etoile devant le joueur, mcmm au centre et une branche de
// couleur par commande. Viser une carte (ou le centre) et cliquer ouvre a la place le graphe
// detaille des flux de donnees de cette commande ; le bouton "Retour" revient a l'etoile.
//
// Entites d'affichage (TextDisplay, BlockDisplay) visibles du seul joueur concerne
// (visibleByDefault = false + showEntity), non persistantes, supprimees au toggle, apres
// TIMEOUT_TICKS sans clic, a la deconnexion, au changement de monde et a l'arret du plugin.
//
// Le clic n'utilise PAS d'entite Interaction (sa portee serait celle du joueur, 3 blocs) : le
// serveur intersecte le regard avec le plan du schema et cherche la carte touchee, comme le
// tableau blanc. Clic gauche marche main vide ; clic droit demande un objet en main (le client
// n'envoie rien sinon). La carte visee grossit un peu pour montrer qu'elle est cliquable.
// Dans un graphe detaille, cliquer un bloc affiche devant le schema l'extrait de code qui fait ce
// travail (ExplainCode) ; cliquer le panneau, ou le meme bloc, le referme.
public final class ExplainGraph implements Listener {

    private static final double DISTANCE = 8.5;
    private static final double TEXT_PX = 1.0 / 40.0;       // un pixel de texte a l'echelle 1, en blocs
    private static final double LINE_PX = 10.0;              // hauteur d'une ligne, en pixels de texte
    private static final double CHAR_PX = 5.6;               // largeur moyenne d'un caractere
    private static final int GROW_TICKS = 10;
    private static final long TIMEOUT_TICKS = 20L * 60 * 5;
    private static final float HOVER_GROW = 1.12f;
    private static final long CLICK_DEBOUNCE_MS = 250;

    // Etoile
    private static final double STAR_RX = 6.2, STAR_RY = 3.7;
    private static final float CARD_SCALE = 0.55f;
    private static final int CARD_LW = 190;
    private static final float NODE_CUBE = 0.32f;

    // Graphe detaille
    private static final double COL_SP = 3.4, ROW_SP = 2.2;
    private static final float NODE_SCALE = 0.5f;
    private static final int NODE_LW = 150;
    private static final float LABEL_SCALE = 0.36f;
    private static final int LABEL_LW = 100;
    private static final float EDGE_THICK = 0.05f;

    private static final int STAR = -100, BACK = -2, CENTER = -1, CODE = -3, NODE_BASE = 1000;

    // Panneau de code : un peu devant le plan du schema pour passer au-dessus des cartes
    private static final double CODE_FRONT = 0.7;
    private static final float CODE_SCALE = 0.62f;
    private static final double CODE_CHAR_PX = 5.0;

    private final org.bukkit.plugin.java.JavaPlugin plugin;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    // Zone cliquable dans le plan du schema (coordonnees droite / haut, en blocs)
    private record Hit(double x, double y, double hw, double hh, int target, TextDisplay display, float scale) {}

    private static final class Session {
        final List<Entity> entities = new ArrayList<>();
        final List<BukkitTask> tasks = new ArrayList<>();
        final List<Hit> hits = new ArrayList<>();
        Location center;
        Vector right, up, fwd;
        Hit hovered;
        String flowKey;
        List<Node> nodes = List.of();
        String codeNode;
        TextDisplay codePanel;
        Hit codeHit;
        long lastClickMs;
        BukkitTask timeout;
        BukkitTask hoverTask;
    }

    public ExplainGraph(org.bukkit.plugin.java.JavaPlugin plugin) {
        this.plugin = plugin;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    public boolean isShown(Player player) {
        return sessions.containsKey(player.getUniqueId());
    }

    public void toggle(Player player) {
        if (isShown(player)) {
            hide(player);
            player.sendMessage(Lang.t("[MinecraftVideo] Schéma fermé.", "[MinecraftVideo] Diagram closed."));
        } else {
            open(player, STAR);
            player.sendMessage(Lang.t("[MinecraftVideo] Schéma ouvert. Visez une commande (ou mcmm au centre) et cliquez pour "
                    + "voir ses flux de données. /vmc explain pour fermer (seul au bout de 5 min sans clic).", "[MinecraftVideo] Diagram open. Aim at a command (or mcmm in the middle) and click to "
                    + "see its data flows. /vmc explain to close (closes by itself after 5 min without a click)."));
        }
    }

    // view : STAR = etoile, CENTER = vue d'ensemble, 0..n-1 = branche
    private void open(Player player, int view) {
        Session old = sessions.remove(player.getUniqueId());
        if (old != null) {
            clear(old);
        }
        Session s = new Session();
        sessions.put(player.getUniqueId(), s);
        Location eye = player.getEyeLocation();
        double yawRad = Math.toRadians(eye.getYaw());
        s.fwd = new Vector(-Math.sin(yawRad), 0, Math.cos(yawRad));
        s.up = new Vector(0, 1, 0);
        s.right = s.fwd.clone().crossProduct(s.up).normalize().multiply(-1);
        s.center = eye.clone().add(s.fwd.clone().multiply(DISTANCE));
        s.center.setYaw(0);
        s.center.setPitch(0);

        if (view == STAR) {
            buildStar(player, s);
        } else if (view == CENTER) {
            s.flowKey = "mcmm";
            buildFlow(player, s, Lang.t("mcmm et le son", "mcmm and sound"), 0xFFFFFF, ExplainFlows.OVERVIEW, Material.WHITE_CONCRETE);
        } else {
            Branch b = ExplainFlows.BRANCHES.get(view);
            s.flowKey = b.command();
            buildFlow(player, s, b.command(), b.rgb(), b.flow(), b.bar());
        }
        s.hoverTask = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> updateHover(player, s), 5L, 2L);
        armTimeout(player, s);
    }

    private void armTimeout(Player player, Session s) {
        if (s.timeout != null) {
            s.timeout.cancel();
        }
        s.timeout = plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (sessions.get(player.getUniqueId()) == s) {
                hide(player);
            }
        }, TIMEOUT_TICKS);
    }

    // ---------------------------------------------------------------- etoile

    private void buildStar(Player player, Session s) {
        TextDisplay title = spawnText(player, at(s, 0, -0.35), Component.text("mcmm", NamedTextColor.WHITE,
                TextDecoration.BOLD), 2.4f, 0, 0xC0101418);
        s.entities.add(title);
        s.hits.add(new Hit(0, 0.0, 0.8, 0.4, CENTER, title, 2.4f));
        s.entities.add(spawnText(player, at(s, 0, -0.9),
                Component.text(Lang.t("moteur natif en C : ffmpeg → couleurs de carte", "native C engine: ffmpeg → map colors"), NamedTextColor.GRAY)
                        .appendNewline()
                        .append(Component.text(Lang.t("+ son : grains du pack (pcm) ou Simple Voice Chat", "+ sound: pack grains (pcm) or Simple Voice Chat"),
                                NamedTextColor.GRAY))
                        .appendNewline()
                        .append(Component.text(Lang.t("cliquez une commande pour voir ses flux", "click a command to see its flows"), NamedTextColor.DARK_AQUA)),
                0.55f, 300, 0x00000000));

        List<Branch> branches = ExplainFlows.BRANCHES;
        int n = branches.size();
        for (int i = 0; i < n; i++) {
            Branch b = branches.get(i);
            double angle = Math.PI / 2 - i * 2 * Math.PI / n;
            double cx = Math.cos(angle), cy = Math.sin(angle);
            double nx = cx * STAR_RX, ny = cy * STAR_RY;
            double len = Math.hypot(nx, ny);
            double ux = nx / len, uy = ny / len;
            int delay = 4 + i * 3;

            spawnBar(player, s, ux * 1.6, uy * 1.6, nx - ux * NODE_CUBE * 0.6, ny - uy * NODE_CUBE * 0.6,
                    b.bar(), 0.07f, delay);
            spawnCube(player, s, nx, ny, b.bar(), NODE_CUBE, delay + GROW_TICKS - 2);

            Component text = Component.text(b.command(), TextColor.color(b.rgb()), TextDecoration.BOLD)
                    .appendNewline()
                    .append(Component.text(b.text(), NamedTextColor.WHITE));
            double[] size = size(b.command(), b.text(), CARD_LW, CARD_SCALE);
            double sideways = Math.abs(cx) > 0.35 ? 1.75 * Math.signum(cx) : 0;
            double vertical = cy > 0.35 ? 0.35 : cy < -0.35 ? -0.35 - size[1] : -size[1] / 2;
            double bx = nx + sideways, by = ny + vertical;
            TextDisplay card = spawnText(player, at(s, bx, by), text, 0.001f, CARD_LW,
                    0xB0000000 | darken(b.rgb()));
            s.entities.add(card);
            s.tasks.add(animate(card, scaleOnly(CARD_SCALE), delay + GROW_TICKS));
            s.hits.add(new Hit(bx, by + size[1] / 2, size[0] / 2, size[1] / 2, i, card, CARD_SCALE));
        }
    }

    // ---------------------------------------------------------------- graphe detaille

    private void buildFlow(Player player, Session s, String command, int rgb, Flow flow, Material bar) {
        double top = (flow.rows() - 1) / 2.0 * ROW_SP;
        double shift = -0.3;

        // Titre, resume et legende des couleurs
        TextDisplay title = spawnText(player, at(s, 0, top + shift + 1.55),
                Component.text(command, TextColor.color(rgb), TextDecoration.BOLD), 1.3f, 0, 0x00000000);
        s.entities.add(title);
        Component legend = Component.text(flow.summary(), NamedTextColor.WHITE).appendNewline()
                .append(legendItem(Lang.t("joueur", "player"), ExplainFlows.PLAYER))
                .append(legendItem(Lang.t("serveur (Java)", "server (Java)"), ExplainFlows.SERVER))
                .append(legendItem(Lang.t("natif (C)", "native (C)"), ExplainFlows.NATIVE))
                .append(legendItem(Lang.t("outil externe", "external tool"), ExplainFlows.EXTERNAL))
                .append(legendItem(Lang.t("client (shaders)", "client (shaders)"), ExplainFlows.CLIENT))
                .appendNewline()
                .append(Component.text(Lang.t("Cliquez un bloc pour voir son code.", "Click a block to see its code."),
                        NamedTextColor.GRAY, TextDecoration.ITALIC));
        s.entities.add(spawnText(player, at(s, 0, top + shift + 0.95), legend, 0.45f, 460, 0x90000000));

        // Noeuds
        Map<String, double[]> rect = new HashMap<>(); // id -> x, yCentre, demi-largeur, demi-hauteur
        s.nodes = flow.nodes();
        int order = 0;
        for (Node node : flow.nodes()) {
            double x = (node.col() - (flow.cols() - 1) / 2.0) * COL_SP;
            double yc = top - node.row() * ROW_SP + shift;
            double[] size = size(node.title(), node.sub(), NODE_LW, NODE_SCALE);
            rect.put(node.id(), new double[]{x, yc, size[0] / 2, size[1] / 2});
            int side = ExplainFlows.sideColor(node.side());
            Component text = Component.text(node.title(), TextColor.color(side), TextDecoration.BOLD)
                    .appendNewline()
                    .append(Component.text(node.sub(), NamedTextColor.GRAY));
            TextDisplay card = spawnText(player, at(s, x, yc - size[1] / 2), text, 0.001f, NODE_LW,
                    0xC8000000 | darken(side));
            s.entities.add(card);
            s.tasks.add(animate(card, scaleOnly(NODE_SCALE), 3 + order * 2));
            s.hits.add(new Hit(x, yc, size[0] / 2, size[1] / 2, NODE_BASE + order, card, NODE_SCALE));
            order++;
        }

        // Fleches avec leur etiquette
        int k = 0;
        for (Edge edge : flow.edges()) {
            double[] a = rect.get(edge.from()), b = rect.get(edge.to());
            if (a == null || b == null) {
                continue;
            }
            double dx = b[0] - a[0], dy = b[1] - a[1];
            double len = Math.hypot(dx, dy);
            double ux = dx / len, uy = dy / len;
            double ta = exitDistance(a, ux, uy) + 0.08, tb = exitDistance(b, ux, uy) + 0.1;
            if (ta + tb >= len - 0.2) {
                continue;
            }
            double sx = a[0] + ux * ta, sy = a[1] + uy * ta;
            double ex = b[0] - ux * tb, ey = b[1] - uy * tb;
            int delay = 6 + order * 2 + k * 2;
            spawnBar(player, s, sx, sy, ex, ey, bar, EDGE_THICK, delay);
            // pointe : deux traits a +-28 degres vers l'arriere
            for (int sign = -1; sign <= 1; sign += 2) {
                double c = Math.cos(Math.toRadians(28) * sign), sn = Math.sin(Math.toRadians(28) * sign);
                double bxv = -(ux * c - uy * sn), byv = -(ux * sn + uy * c);
                spawnBar(player, s, ex, ey, ex + bxv * 0.25, ey + byv * 0.25, bar, EDGE_THICK, delay + GROW_TICKS);
            }
            if (!edge.label().isEmpty()) {
                double mx = (sx + ex) / 2, my = (sy + ey) / 2;
                double[] ls = size(edge.label(), null, LABEL_LW, LABEL_SCALE);
                // Fleche plutot horizontale : etiquette au-dessus ; plutot verticale : a cote
                double lx = Math.abs(uy) > 0.7 ? mx + ls[0] / 2 + 0.12 : mx;
                double ly = Math.abs(uy) > 0.7 ? my - ls[1] / 2 : my + 0.08;
                TextDisplay label = spawnText(player, at(s, lx, ly),
                        Component.text(edge.label(), NamedTextColor.WHITE).decorate(TextDecoration.ITALIC),
                        0.001f, LABEL_LW, 0x00000000);
                s.entities.add(label);
                s.tasks.add(animate(label, scaleOnly(LABEL_SCALE), delay + GROW_TICKS));
            }
            k++;
        }

        // Bouton retour
        String backText = Lang.t("◀ Retour à l'étoile", "◀ Back to the star");
        double bottom = top - (flow.rows() - 1) * ROW_SP + shift - 1.6;
        TextDisplay back = spawnText(player, at(s, 0, bottom),
                Component.text(backText, NamedTextColor.YELLOW, TextDecoration.BOLD), 0.7f, 0,
                0xC0202020);
        s.entities.add(back);
        double[] bs = size(backText, null, 400, 0.7f);
        s.hits.add(new Hit(0, bottom + bs[1] / 2, bs[0] / 2 + 0.1, bs[1] / 2 + 0.05, BACK, back, 0.7f));
    }

    private static Component legendItem(String name, char side) {
        return Component.text("  ■ ", TextColor.color(ExplainFlows.sideColor(side)))
                .append(Component.text(name, NamedTextColor.GRAY));
    }

    // Distance du centre d'un rectangle a son bord dans la direction (ux, uy)
    private static double exitDistance(double[] r, double ux, double uy) {
        double tx = Math.abs(ux) < 1e-6 ? Double.MAX_VALUE : r[2] / Math.abs(ux);
        double ty = Math.abs(uy) < 1e-6 ? Double.MAX_VALUE : r[3] / Math.abs(uy);
        return Math.min(tx, ty);
    }

    // ---------------------------------------------------------------- clic et survol

    @EventHandler(priority = EventPriority.LOW)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() == Action.PHYSICAL || event.getHand() == EquipmentSlot.OFF_HAND) {
            return;
        }
        Player player = event.getPlayer();
        Session s = sessions.get(player.getUniqueId());
        if (s == null) {
            return;
        }
        Hit hit = pick(player, s);
        if (hit == null) {
            return;
        }
        event.setCancelled(true);
        long now = System.currentTimeMillis();
        if (now - s.lastClickMs < CLICK_DEBOUNCE_MS) {
            return;
        }
        s.lastClickMs = now;
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
        if (hit.target() == CODE) {
            closeCode(s);
            armTimeout(player, s);
        } else if (hit.target() >= NODE_BASE) {
            showCode(player, s, s.nodes.get(hit.target() - NODE_BASE));
            armTimeout(player, s);
        } else {
            open(player, hit.target() == BACK ? STAR : hit.target());
        }
    }

    // ---------------------------------------------------------------- panneau de code

    private void showCode(Player player, Session s, Node node) {
        boolean same = node.id().equals(s.codeNode);
        closeCode(s);
        if (same) {
            return;
        }
        ExplainCode.Ref ref = ExplainCode.find(s.flowKey, node.id());
        ExplainCode.Snippet snip = ref == null ? null : ExplainCode.load(plugin, ref);
        if (snip == null) {
            player.sendActionBar(Component.text(Lang.t("Pas d'extrait de code pour ce bloc.",
                    "No code excerpt for this block."), NamedTextColor.GRAY));
            return;
        }
        Component text = ExplainCode.render(snip).appendNewline()
                .append(Component.text(Lang.t("clic : fermer", "click: close"), NamedTextColor.DARK_GRAY,
                        TextDecoration.ITALIC));
        int maxLen = snip.ref().path().length() + 8;
        for (String l : snip.lines()) {
            maxLen = Math.max(maxLen, l.length() + 6);
        }
        double w = (maxLen * CODE_CHAR_PX + 8) * TEXT_PX * CODE_SCALE;
        double h = ((snip.lines().size() + 2) * LINE_PX + 4) * TEXT_PX * CODE_SCALE;
        Location loc = at(s, 0, -h / 2).subtract(s.fwd.clone().multiply(CODE_FRONT));
        TextDisplay panel = loc.getWorld().spawn(loc, TextDisplay.class, e -> {
            common(e, player);
            e.text(text);
            e.setBillboard(Display.Billboard.CENTER);
            e.setAlignment(TextDisplay.TextAlignment.LEFT);
            e.setLineWidth(2000);
            e.setShadowed(false);
            e.setDefaultBackground(false);
            e.setBackgroundColor(Color.fromARGB(0xF0101418));
            e.setTransformation(scaleOnly(0.001f));
        });
        s.entities.add(panel);
        s.tasks.add(animate(panel, scaleOnly(CODE_SCALE), 0));
        // zone cliquable projetee sur le plan du schema (le panneau est plus pres du joueur)
        double k = DISTANCE / (DISTANCE - CODE_FRONT);
        s.codeHit = new Hit(0, 0, w / 2 * k, h / 2 * k, CODE, null, CODE_SCALE);
        s.hits.add(0, s.codeHit);
        s.codePanel = panel;
        s.codeNode = node.id();
        player.sendMessage(Component.text("[MinecraftVideo] " + node.title() + " → ", NamedTextColor.GRAY)
                .append(Component.text(snip.ref().path() + ":" + snip.firstLine(), NamedTextColor.YELLOW)));
    }

    private static void closeCode(Session s) {
        if (s.codePanel != null) {
            s.codePanel.remove();
            s.entities.remove(s.codePanel);
        }
        if (s.codeHit != null) {
            s.hits.remove(s.codeHit);
        }
        if (s.hovered == s.codeHit) {
            s.hovered = null;
        }
        s.codePanel = null;
        s.codeHit = null;
        s.codeNode = null;
    }

    private void updateHover(Player player, Session s) {
        if (!player.isOnline()) {
            return;
        }
        Hit h = pick(player, s);
        if (h == s.hovered) {
            return;
        }
        if (s.hovered != null && s.hovered.display() != null && s.hovered.display().isValid()) {
            setScale(s.hovered.display(), s.hovered.scale());
        }
        if (h != null && h.display() != null && h.display().isValid()) {
            setScale(h.display(), h.scale() * HOVER_GROW);
        }
        s.hovered = h;
    }

    private void setScale(TextDisplay d, float scale) {
        d.setInterpolationDelay(0);
        d.setInterpolationDuration(3);
        d.setTransformation(scaleOnly(scale));
    }

    // Carte visee : intersection du regard avec le plan du schema
    private Hit pick(Player player, Session s) {
        Location eye = player.getEyeLocation();
        if (!eye.getWorld().equals(s.center.getWorld())) {
            return null;
        }
        Vector dir = eye.getDirection();
        double denom = dir.dot(s.fwd);
        if (denom < 1e-3) {
            return null;
        }
        double t = s.center.toVector().subtract(eye.toVector()).dot(s.fwd) / denom;
        if (t < 0.5 || t > 64) {
            return null;
        }
        Vector p = eye.toVector().add(dir.multiply(t)).subtract(s.center.toVector());
        double x = p.dot(s.right), y = p.dot(s.up);
        for (Hit h : s.hits) {
            if (Math.abs(x - h.x()) <= h.hw() && Math.abs(y - h.y()) <= h.hh()) {
                return h;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- cycle de vie

    public void hide(Player player) {
        Session s = sessions.remove(player.getUniqueId());
        if (s != null) {
            clear(s);
        }
    }

    public void hideAll() {
        for (UUID id : List.copyOf(sessions.keySet())) {
            Session s = sessions.remove(id);
            if (s != null) {
                clear(s);
            }
        }
    }

    private static void clear(Session s) {
        s.tasks.forEach(BukkitTask::cancel);
        if (s.timeout != null) {
            s.timeout.cancel();
        }
        if (s.hoverTask != null) {
            s.hoverTask.cancel();
        }
        s.entities.forEach(Entity::remove);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        hide(event.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        hide(event.getPlayer());
    }

    // ---------------------------------------------------------------- entites

    private static Location at(Session s, double x, double y) {
        return s.center.clone().add(s.right.clone().multiply(x)).add(s.up.clone().multiply(y));
    }

    // Barre entre deux points du plan, qui pousse depuis le premier.
    private void spawnBar(Player player, Session s, double x0, double y0, double x1, double y1, Material material,
                          float thick, int delay) {
        Location a = at(s, x0, y0), b = at(s, x1, y1);
        Vector seg = b.toVector().subtract(a.toVector());
        float len = (float) seg.length();
        if (len < 0.01f) {
            return;
        }
        Vector3f d = new Vector3f((float) seg.getX(), (float) seg.getY(), (float) seg.getZ()).normalize();
        Quaternionf rot = new Quaternionf().rotationTo(new Vector3f(1, 0, 0), d);
        Vector3f half = rot.transform(new Vector3f(0, thick / 2, thick / 2)).negate();
        BlockDisplay bar = spawnBlock(player, a, material,
                new Transformation(half, rot, new Vector3f(0.001f, thick, thick), new Quaternionf()));
        s.entities.add(bar);
        s.tasks.add(animate(bar, new Transformation(half, rot, new Vector3f(len, thick, thick), new Quaternionf()),
                delay));
    }

    private void spawnCube(Player player, Session s, double x, double y, Material material, float size, int delay) {
        float hs = size / 2;
        BlockDisplay cube = spawnBlock(player, at(s, x, y), material,
                new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(0.001f), new Quaternionf()));
        s.entities.add(cube);
        s.tasks.add(animate(cube, new Transformation(new Vector3f(-hs, -hs, -hs), new Quaternionf(),
                new Vector3f(size), new Quaternionf()), delay));
    }

    private BukkitTask animate(Display display, Transformation target, int delayTicks) {
        return plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!display.isValid()) {
                return;
            }
            display.setInterpolationDelay(0);
            display.setInterpolationDuration(GROW_TICKS);
            display.setTransformation(target);
        }, delayTicks);
    }

    private BlockDisplay spawnBlock(Player viewer, Location loc, Material material, Transformation t) {
        return loc.getWorld().spawn(loc, BlockDisplay.class, e -> {
            common(e, viewer);
            e.setBlock(material.createBlockData());
            e.setTransformation(t);
        });
    }

    private TextDisplay spawnText(Player viewer, Location loc, Component text, float scale, int lineWidth, int argb) {
        return loc.getWorld().spawn(loc, TextDisplay.class, e -> {
            common(e, viewer);
            e.text(text);
            e.setBillboard(Display.Billboard.CENTER);
            e.setAlignment(TextDisplay.TextAlignment.CENTER);
            if (lineWidth > 0) {
                e.setLineWidth(lineWidth);
            }
            e.setShadowed(true);
            e.setDefaultBackground(false);
            e.setBackgroundColor(Color.fromARGB(argb));
            e.setTransformation(scaleOnly(scale));
        });
    }

    private void common(Display e, Player viewer) {
        e.setPersistent(false);
        e.setVisibleByDefault(false);
        e.setBrightness(new Display.Brightness(15, 15));
        e.setViewRange(4f);
        viewer.showEntity(plugin, e);
    }

    private static Transformation scaleOnly(float s) {
        return new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(s), new Quaternionf());
    }

    // Taille estimee (largeur, hauteur en blocs) d'un texte titre + corps apres retour a la ligne.
    private static double[] size(String title, String body, int lineWidthPx, float scale) {
        double titlePx = Math.min(lineWidthPx, title.length() * (CHAR_PX + 0.8));
        int lines = (int) Math.ceil(title.length() * (CHAR_PX + 0.8) / lineWidthPx);
        double widthPx = titlePx;
        if (body != null) {
            double bodyPx = body.length() * CHAR_PX;
            lines += (int) Math.ceil(bodyPx / lineWidthPx);
            widthPx = Math.max(widthPx, Math.min(lineWidthPx, bodyPx));
        }
        double w = (widthPx + 4) * TEXT_PX * scale;
        double h = (Math.max(1, lines) * LINE_PX + 2) * TEXT_PX * scale;
        return new double[]{w, h};
    }

    private static int darken(int rgb) {
        int r = (rgb >> 16 & 0xFF) / 6, g = (rgb >> 8 & 0xFF) / 6, b = (rgb & 0xFF) / 6;
        return r << 16 | g << 8 | b;
    }
}
