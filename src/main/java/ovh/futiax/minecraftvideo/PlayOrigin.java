package ovh.futiax.minecraftvideo;


import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ProxiedCommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

// Ou placer l'ecran d'un /video play : devant le joueur (comportement historique), ou a une
// position donnee par "at <x> <y> <z> [yaw]" pour que la console et les command blocks puissent
// lancer une video dans le monde. La position est celle du SPECTATEUR (comme la position du
// joueur avant) : l'ecran est pose devant elle, dans la direction yaw. "~" est relatif a la
// source de la commande (joueur, entite d'un /execute as, ou command block).
final class PlayOrigin {

    // Initiateur des lectures lancees sans joueur (console, command block) : getPlayer() rend null.
    static final UUID CONSOLE_ID = new UUID(0L, 0L);

    final Location anchor;   // position + yaw du spectateur
    final Player player;     // joueur derriere la commande, null pour console / command block
    final String[] args;     // args sans la partie "at ..."
    final boolean explicit;  // true si "at ..." a ete donne

    private PlayOrigin(Location anchor, Player player, String[] args, boolean explicit) {
        this.anchor = anchor;
        this.player = player;
        this.args = args;
        this.explicit = explicit;
    }

    // Le joueur derriere l'emetteur : lui-meme, ou l'appele d'un /execute as <joueur> run ...
    static Player playerOf(CommandSender sender) {
        if (sender instanceof Player p) {
            return p;
        }
        if (sender instanceof ProxiedCommandSender proxied && proxied.getCallee() instanceof Player p) {
            return p;
        }
        return null;
    }

    // Position de reference pour "~" (null pour la console)
    private static Location baseOf(CommandSender sender) {
        CommandSender s = sender instanceof ProxiedCommandSender proxied ? proxied.getCallee() : sender;
        if (s instanceof Entity entity) {
            return entity.getLocation().clone();
        }
        if (s instanceof BlockCommandSender block) {
            return block.getBlock().getLocation().add(0.5, 0.0, 0.5);
        }
        return null;
    }

    // args = arguments de /video (args[0] = "play"). Leve IllegalArgumentException avec un
    // message pour l'emetteur si la position manque ou est invalide.
    static PlayOrigin resolve(CommandSender sender, String[] args) {
        Player player = playerOf(sender);
        int at = -1;
        for (int i = 2; i < args.length; i++) {
            if (args[i].equalsIgnoreCase("at")) {
                at = i;
                break;
            }
        }
        if (at < 0) {
            Location base = baseOf(sender);
            if (player == null) {
                throw new IllegalArgumentException(Lang.t("Seul un joueur peut lancer une vidéo sans position.", "Only a player can start a video without a position.")
                        + " Ajoute : at <x> <y> <z> [yaw]");
            }
            return new PlayOrigin(base != null ? base : player.getLocation().clone(), player, args, false);
        }
        int n = args.length - at - 1;
        if (n < 3 || n > 4) {
            throw new IllegalArgumentException(Lang.t("Utilisation : ... at <x> <y> <z> [yaw]", "Usage: ... at <x> <y> <z> [yaw]"));
        }
        Location base = baseOf(sender);
        World world = base != null ? base.getWorld() : Bukkit.getWorlds().get(0);
        double x = coord(args[at + 1], base == null ? null : base.getX());
        double y = coord(args[at + 2], base == null ? null : base.getY());
        double z = coord(args[at + 3], base == null ? null : base.getZ());
        float yaw = n == 4 ? (float) coord(args[at + 4], base == null ? null : (double) base.getYaw())
                : base != null ? base.getYaw() : 0f;
        Location anchor = new Location(world, x, y, z, yaw, 0f);
        return new PlayOrigin(anchor, player, Arrays.copyOf(args, at), true);
    }

    private static double coord(String token, Double base) {
        String t = token.toLowerCase(Locale.ROOT);
        try {
            if (t.startsWith("~")) {
                if (base == null) {
                    throw new IllegalArgumentException(Lang.t("'~' a besoin d'une position (joueur ou command block) ;", "'~' needs a position (player or command block);")
                            + Lang.t(" la console doit donner des coordonnées absolues.", " the console must give absolute coordinates."));
                }
                return base + (t.length() > 1 ? Double.parseDouble(t.substring(1)) : 0.0);
            }
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(Lang.t("Coordonnée invalide : ", "Invalid coordinate: ") + token);
        }
    }
}
