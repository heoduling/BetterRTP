package me.SuperRonanCraft.BetterRTP.player.events;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import me.SuperRonanCraft.BetterRTP.references.customEvents.RTP_TeleportPostEvent;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.PluginManager;

public class EventListener implements Listener {
    private final Interact interact = new Interact();

    @EventHandler
    public void onDialogClick(PlayerCustomClickEvent event) {
        var key = event.getIdentifier();
        if (!key.namespace().equals("betterrtp") || !key.value().startsWith("return/")
                || !(event.getCommonConnection() instanceof PlayerGameConnection connection)) return;
        Player player = connection.getPlayer();
        var entry = BetterRTP.getInstance().getRTP().getEntry();
        AsyncHandler.syncAtEntity(player, () -> entry.choose(player, key.value()));
    }

    public void registerEvents(BetterRTP pl) {
        PluginManager pm = pl.getServer().getPluginManager();
        pm.registerEvents(this, pl);
        // On Luminol-based cores, long same-world teleportAsync calls can skip
        // PlayerTeleportEvent. Resolve the optional public event once on enable.
        try {
            var type = Class.forName("me.earthme.luminol.api.entity.EntityTeleportAsyncEvent")
                    .asSubclass(Event.class);
            var entity = type.getMethod("getEntity");
            var destination = type.getMethod("getDestination");
            var cause = type.getMethod("getTeleportCause");
            pm.registerEvent(type, this, EventPriority.MONITOR, (listener, event) -> {
                try {
                    if (entity.invoke(event) instanceof Player player) {
                        Location to = (Location) destination.invoke(event);
                        pl.getRTP().getGroups().departed(player.getUniqueId(), to);
                        pl.getRTP().getEntry().moving(player, null, to, (PlayerTeleportEvent.TeleportCause) cause.invoke(event));
                    }
                } catch (ReflectiveOperationException error) {
                    throw new EventException(error);
                }
            }, pl, true);
        } catch (ClassNotFoundException absent) {
            // Standard Bukkit events cover cores without this extension.
        } catch (NoSuchMethodException error) {
            pl.getLogger().warning("Unsupported async teleport event: " + error);
        }
    }

    public void load() {
        interact.load();
    }

    @EventHandler
    private void onLeave(PlayerQuitEvent e) {
        BetterRTP.getInstance().getRTP().getEntry().leave(e.getPlayer());
        Leave.event(e);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    private void died(org.bukkit.event.entity.PlayerDeathEvent e) {
        BetterRTP.getInstance().getRTP().getEntry().leave(e.getEntity());
    }

    @EventHandler
    private void onJoin(PlayerJoinEvent e) {
        BetterRTP.getInstance().getRTP().getEntry().join(e.getPlayer());
        Join.event(e);
    }

    @EventHandler
    private void onInteract(PlayerInteractEvent e) {
        interact.event(e);
    }

    @EventHandler
    private void interact(SignChangeEvent e) {
        interact.createSign(e);
    }

    @EventHandler
    private void click(InventoryClickEvent e) {
        Click.click(e);
    }

    @EventHandler
    private void teleport(PlayerTeleportEvent e) {
        Teleport.tpEvent(e);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    private void afterTeleport(PlayerTeleportEvent e) {
        BetterRTP.getInstance().getRTP().getEntry().moving(e.getPlayer(), e.getFrom(), e.getTo(), e.getCause());
        BetterRTP.getInstance().getRTP().getGroups().departed(e.getPlayer().getUniqueId(), e.getTo());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    private void addedToWorld(com.destroystokyo.paper.event.entity.EntityAddToWorldEvent e) {
        if (!(e.getEntity() instanceof Player p) || e.getWorld() != p.getWorld()) return;
        var rtp = BetterRTP.getInstance().getRTP();
        rtp.getEntry().added(p);
        rtp.getTeleport().observeArrival(p);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    private void changedWorld(PlayerChangedWorldEvent e) {
        BetterRTP.getInstance().getRTP().getEntry().confirm(e.getPlayer());
        BetterRTP.getInstance().getRTP().getGroups().departed(e.getPlayer().getUniqueId(), e.getPlayer().getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    private void respawned(PlayerRespawnEvent e) {
        BetterRTP.getInstance().getRTP().getGroups().departed(e.getPlayer().getUniqueId(), e.getRespawnLocation());
    }

    @EventHandler
    private void rtpPost(RTP_TeleportPostEvent e) {
        Custom.postRTP(e);
    }

    @EventHandler
    private void onRespawn(PlayerRespawnEvent e) {
        Death.respawnEvent(e);
    }

    @EventHandler
    private void onDamage(EntityDamageEvent e) {
        Damage.onEntityDamage(e);
    }
}
