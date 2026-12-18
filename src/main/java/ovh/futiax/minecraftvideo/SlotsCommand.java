package ovh.futiax.minecraftvideo;


import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// /slots [n] : limite de joueurs changee a chaud (Bukkit.setMaxPlayers), pour un test de charge
// par paliers. Personne n'est expulse : on refuse seulement les nouvelles connexions au-dela.
// Valeur en memoire : au redemarrage, server.properties (max-players) reprend la main.
// /slots private [add|remove <pseudo>] : slots reserves (config reserved-slots, enregistree) :
// ces joueurs entrent meme serveur plein.
final class SlotsCommand implements TabExecutor, Listener {

    private static final String KEY = "reserved-slots";

    private final MinecraftVideoPlugin plugin;

    SlotsCommand(MinecraftVideoPlugin plugin) {
        this.plugin = plugin;
    }

    private List<String> reserved() {
        return plugin.getConfig().getStringList(KEY);
    }

    @EventHandler
    public void onFullCheck(io.papermc.paper.event.player.PlayerServerFullCheckEvent event) {
        String name = event.getPlayerProfile().getName();
        if (event.isAllowed() || name == null) {
            return;
        }
        for (String r : reserved()) {
            if (r.equalsIgnoreCase(name)) {
                event.allow(true);
                plugin.getLogger().info(Lang.t("Slot réservé : ", "Reserved slot: ") + name + Lang.t(" entre sur un serveur plein.", " joins a full server."));
                return;
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        int online = Bukkit.getOnlinePlayers().size();
        if (args.length == 0) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Joueurs : ", "[MinecraftVideo] Players: ") + online + " / " + Bukkit.getMaxPlayers()
                    + Lang.t(". Pour changer : /", ". To change: /") + label + Lang.t(" <n> (jusqu'au redémarrage). Réservés : ", " <n> (until restart). Reserved: ") + listText() + ".");
            return true;
        }
        if (args[0].equalsIgnoreCase("private") || args[0].equalsIgnoreCase("reserved")) {
            handlePrivate(sender, label, args);
            return true;
        }
        int n;
        try {
            n = Integer.parseInt(args[0]);
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label + Lang.t(" [nombre max] | /", " [max count] | /") + label + Lang.t(" private [add|remove <joueur>]", " private [add|remove <player>]"));
            return true;
        }
        if (n < 1 || n > 1000) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Choisis entre 1 et 1000.", "[MinecraftVideo] Pick between 1 and 1000."));
            return true;
        }
        Bukkit.setMaxPlayers(n);
        sender.sendMessage(Lang.t("[MinecraftVideo] Limite de joueurs réglée à ", "[MinecraftVideo] Player limit set to ") + n + " (" + online + Lang.t(" en ligne", " online")
                + (online > n ? Lang.t(", personne n'est expulsé, les nouvelles connexions sont refusées", ", nobody is kicked, new logins are refused") : "") + Lang.t("). Jusqu'au redémarrage.", "). Until restart."));
        plugin.getLogger().info(Lang.t("Limite de joueurs réglée à ", "Player limit set to ") + n + Lang.t(" par ", " by ") + sender.getName());
        return true;
    }

    private void handlePrivate(CommandSender sender, String label, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(Lang.t("[MinecraftVideo] Slots réservés : ", "[MinecraftVideo] Reserved slots: ") + listText()
                    + Lang.t(". Pour changer : /", ". To change: /") + label + Lang.t(" private add|remove <joueur>.", " private add|remove <player>."));
            return;
        }
        String op = args[1].toLowerCase(Locale.ROOT);
        String name = args[2];
        List<String> list = new ArrayList<>(reserved());
        boolean present = list.removeIf(r -> r.equalsIgnoreCase(name));
        switch (op) {
            case "add" -> {
                list.add(name);
                save(list);
                sender.sendMessage("[MinecraftVideo] " + name + (present ? Lang.t(" avait déjà", " already had") : " a maintenant")
                        + Lang.t(" un slot réservé. Réservés : ", " a reserved slot. Reserved: ") + listText() + ".");
            }
            case "remove", "del", "rm" -> {
                if (!present) {
                    sender.sendMessage("[MinecraftVideo] " + name + Lang.t(" n'avait pas de slot réservé.", " had no reserved slot."));
                    return;
                }
                save(list);
                sender.sendMessage("[MinecraftVideo] " + name + Lang.t(" n'a plus de slot réservé. Réservés : ", " no longer has a reserved slot. Reserved: ")
                        + listText() + ".");
            }
            default -> sender.sendMessage(Lang.t("Utilisation : /", "Usage: /") + label + Lang.t(" private add|remove <joueur>", " private add|remove <player>"));
        }
    }

    private void save(List<String> list) {
        plugin.getConfig().set(KEY, list);
        plugin.saveConfig();
    }

    private String listText() {
        List<String> list = reserved();
        return list.isEmpty() ? Lang.t("aucun", "none") : String.join(", ", list);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.addAll(List.of("private", "5", "10", "15", "20"));
        } else if (args.length == 2 && args[0].equalsIgnoreCase("private")) {
            out.addAll(List.of("add", "remove"));
        } else if (args.length == 3 && args[0].equalsIgnoreCase("private")) {
            if (args[1].equalsIgnoreCase("remove")) {
                out.addAll(reserved());
            } else {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    out.add(p.getName());
                }
            }
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(prefix));
        return out;
    }
}
