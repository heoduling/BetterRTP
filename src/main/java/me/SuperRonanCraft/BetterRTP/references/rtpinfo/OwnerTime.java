package me.SuperRonanCraft.BetterRTP.references.rtpinfo;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

/** Optional public API. Never retain a provider in a request or load a second copy of its classes. */
public final class OwnerTime implements Listener {
    private static final String NAME = "NewbieTeleportGuard";
    private final Logger logger;
    private final AtomicLong nextWarning = new AtomicLong();
    private volatile MethodHandle query;

    public OwnerTime(Plugin plugin) {
        logger = plugin.getLogger();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Plugin provider = Bukkit.getPluginManager().getPlugin(NAME);
        if (provider != null && provider.isEnabled()) bind(provider);
    }

    private void bind(Plugin plugin) {
        try {
            query = MethodHandles.publicLookup().findVirtual(plugin.getClass(), "getOrRequestPlayedTicks",
                    MethodType.methodType(long.class, UUID.class)).bindTo(plugin);
            logger.info("Connected to NewbieTeleportGuard v" + plugin.getDescription().getVersion());
        } catch (ReflectiveOperationException | LinkageError error) {
            clear();
            warn();
        }
    }

    @EventHandler
    public void enable(PluginEnableEvent event) {
        if (NAME.equals(event.getPlugin().getName())) bind(event.getPlugin());
    }

    @EventHandler
    public void disable(PluginDisableEvent event) {
        if (NAME.equals(event.getPlugin().getName())) clear();
    }

    public void clear() {
        query = null;
    }

    private void warn() {
        long now = System.currentTimeMillis(), next = nextWarning.get();
        if (now >= next && nextWarning.compareAndSet(next, now + 60000))
            logger.warning("NewbieTeleportGuard v21 API unavailable. Nearby owners treated as unknown.");
    }

    private long read(UUID owner) {
        MethodHandle method = query;
        if (method != null) {
            try {
                return (long) method.invokeExact(owner);
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError fatal) throw fatal;
            }
        }
        warn();
        return -1;
    }

    public static final class Budget {
        private final Map<UUID, Long> values = new HashMap<>(2);

        public boolean avoid(OwnerTime source, UUID owner, long limit) {
            if (owner == null) return true;
            Long ticks = values.get(owner);
            if (ticks == null) {
                if (values.size() >= 2) return true;
                ticks = source.read(owner);
                values.put(owner, ticks);
            }
            return ticks < 0 || ticks >= limit;
        }
    }
}
