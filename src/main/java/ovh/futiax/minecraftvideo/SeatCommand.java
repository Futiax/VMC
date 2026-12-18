package ovh.futiax.minecraftvideo;


import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

// /seat [all|<joueur>] : spectateur face a l'ecran, camera verrouillee (ScreenCamera.seat).
// /seat off [all|<joueur>] : rend le mode de jeu et la position d'avant. Sans argument = tout le
// monde (en ligne). Sneak libere aussi chaque joueur.
final class SeatCommand implements TabExecutor {

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        boolean off = args.length > 0 && args[0].equalsIgnoreCase("off");
        String who = args.length > (off ? 1 : 0) ? args[off ? 1 : 0] : "all";
        Collection<? extends Player> targets;
        if (who.equalsIgnoreCase("all") || who.equals("@a")) {
            targets = Bukkit.getOnlinePlayers();
        } else {
            Player p = Bukkit.getPlayerExact(who);
            if (p == null) {
                sender.sendMessage(Lang.t("[MinecraftVideo] Aucun joueur en ligne nommé ", "[MinecraftVideo] No online player named ") + who + ".");
                return true;
            }
            targets = List.of(p);
        }
        int done = 0;
        String error = null;
        for (Player p : new ArrayList<>(targets)) {
            if (off) {
                if (ScreenCamera.unwatch(p)) {
                    done++;
                }
                continue;
            }
            String e = ScreenCamera.seat(p);
            if (e == null) {
                done++;
            } else {
                error = e;
                if (!ScreenCamera.hasScreen()) {
                    break;
                }
            }
        }
        if (error != null && done == 0) {
            sender.sendMessage("[MinecraftVideo] " + error);
        } else {
            sender.sendMessage("[MinecraftVideo] " + done + (off ? Lang.t(" joueur(s) libéré(s).", " player(s) released.") : Lang.t(" joueur(s) installé(s) (s'accroupir pour sortir).", " player(s) seated (sneak to leave).")));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length <= 1) {
            out.add("off");
        }
        if (args.length <= 2) {
            out.add("all");
            for (Player p : Bukkit.getOnlinePlayers()) {
                out.add(p.getName());
            }
        }
        out.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(prefix));
        return out;
    }
}
