package ovh.futiax.doommc;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;

// Pendant /doom : clic gauche = tirer, clic droit = utiliser, barre d'outils = armes. Les clics ne
// touchent pas le monde Minecraft (blocs proteges, meme en creatif).
public final class DoomListener implements Listener {

    private final DoomMc plugin;

    public DoomListener(DoomMc plugin) {
        this.plugin = plugin;
    }

    private DoomGames.Controls controls(org.bukkit.entity.Player player) {
        return plugin.getGames().controls(player);
    }

    // Le balancement du bras part a chaque clic gauche, dans le vide comme sur un bloc
    @EventHandler
    public void onSwing(PlayerAnimationEvent event) {
        DoomGames.Controls c = controls(event.getPlayer());
        if (c != null) {
            DoomGames.fire(c);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent event) {
        DoomGames.Controls c = controls(event.getPlayer());
        if (c == null) {
            return;
        }
        event.setCancelled(true);
        if (event.getAction() == Action.RIGHT_CLICK_AIR || event.getAction() == Action.RIGHT_CLICK_BLOCK) {
            DoomGames.use(c);
        }
    }

    // Clic droit sur une entite (un autre joueur a cote) = utiliser, sans toucher l'entite
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        DoomGames.Controls c = controls(event.getPlayer());
        if (c != null) {
            event.setCancelled(true);
            DoomGames.use(c);
        }
    }

    // Un joueur en partie ne prend ni ne donne de degats Minecraft : un coup ou une chute le
    // deplacerait (recul), et il est fige, incapable de se defendre.
    @EventHandler(priority = EventPriority.LOWEST)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player p && plugin.getGames().isPlaying(p)) {
            event.setCancelled(true);
        } else if (event instanceof EntityDamageByEntityEvent byEntity
                && byEntity.getDamager() instanceof Player p && plugin.getGames().isPlaying(p)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onHotbar(PlayerItemHeldEvent event) {
        DoomGames.Controls c = controls(event.getPlayer());
        if (c != null) {
            DoomGames.selectWeapon(c, event.getNewSlot());
        }
    }
}
