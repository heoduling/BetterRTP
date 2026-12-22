package me.SuperRonanCraft.BetterRTP.player.rtp;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.references.PermissionNode;
import me.SuperRonanCraft.BetterRTP.references.helpers.HelperRTP;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import me.SuperRonanCraft.BetterRTP.versions.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import static org.bukkit.persistence.PersistentDataType.STRING;

/** All player data is read and written on the owning entity thread. */
public final class SurvivalEntry {
    private static final NamespacedKey START = new NamespacedKey("betterrtp", "start_v1");
    private static final NamespacedKey BACK = new NamespacedKey("betterrtp", "back_v1");
    private record Route(String city, String survival) {
        boolean city(World w) { return w.getKey().toString().equals(city); }
        boolean survival(World w) { return w.getName().equals(survival) && !city(w); }
    }

    private volatile Route route;
    private final Map<UUID, Crossing> crossings = new ConcurrentHashMap<>();
    private final Map<UUID, ReturnTrip> returns = new ConcurrentHashMap<>();
    private record Choice(Player player, Route route, String saved, ReturnDialog dialog) {}
    private final Map<UUID, Choice> choices = new ConcurrentHashMap<>();

    void configure(ConfigurationSection config) {
        route = config.getBoolean("SurvivalEntry.Enabled", true)
                ? new Route(config.getString("SurvivalEntry.CityKey", "worlds:main_city"),
                            config.getString("SurvivalEntry.World", "world")) : null;
        dismissAll();
    }

    public void close() {
        route = null;
        crossings.clear();
        returns.clear();
        dismissAll();
    }

    private void dismissAll() {
        choices.forEach((id, choice) -> {
            if (choices.remove(id, choice)) choice.dialog.close(true);
        });
    }

    private void dismiss(Player p) {
        UUID id = p.getUniqueId();
        Choice choice = choices.get(id);
        if (choice != null && choice.player == p && choices.remove(id, choice)) choice.dialog.close(true);
    }

    private static boolean current(Player p) {
        return p.isOnline() && !p.isDead() && Bukkit.getPlayer(p.getUniqueId()) == p;
    }

    public void join(Player p) {
        Route r = route;
        if (r == null) return;
        var data = p.getPersistentDataContainer();
        if (!p.hasPlayedBefore() && !data.has(START) && !data.has(BACK))
            data.set(START, STRING, "pending " + r.survival);
        visit(p, r);
    }

    private static void visit(Player p, Route r) {
        if (!r.survival(p.getWorld())) return;
        var data = p.getPersistentDataContainer();
        // A return belongs to the preceding survival visit only. This also covers
        // entering by menu, admin teleport or login without using the NPC.
        if (data.has(BACK)) data.remove(BACK);
        if (("pending " + r.survival).equals(data.get(START, STRING)))
            data.set(START, STRING, "visited " + r.survival);
    }

    public void leave(Player p) {
        UUID id = p.getUniqueId();
        dismiss(p);
        crossings.computeIfPresent(id, (key, c) -> c.player == p ? null : c);
        ReturnTrip trip = returns.get(id);
        if (trip != null && trip.player == p) trip.release();
    }

    // Shiroha can omit PlayerChangedWorldEvent. Its tracking-start event observes
    // the actual destination before client movement and the teleport future.
    private record Crossing(Player player, Route route, Location from, Location to) {}

    public void added(Player p) {
        if (!AsyncHandler.isOwnedByCurrentRegion(p) || !current(p)) return;
        dismiss(p);
        Crossing c = crossings.get(p.getUniqueId());
        if (c != null && c.player == p && c.to.getWorld() != p.getWorld()) {
            crossings.remove(p.getUniqueId(), c);
        }
        confirm(p);
    }

    public void moving(Player p, Location from, Location to, TeleportCause cause) {
        Route r = route;
        if (r == null || !AsyncHandler.isOwnedByCurrentRegion(p)) return;
        UUID id = p.getUniqueId();
        confirm(p);
        crossings.remove(id);
        if (to == null || !current(p)) return;
        if (from == null) from = p.getLocation();
        if (from.getWorld() != p.getWorld() || from.getWorld() == to.getWorld()) return;
        boolean home = r.survival(from.getWorld()) && r.city(to.getWorld())
                && (cause == TeleportCause.COMMAND || cause == TeleportCause.PLUGIN);
        if (!home && !r.survival(to.getWorld())) return;
        Crossing crossing = new Crossing(p, r, from.clone(), to.clone());
        crossings.put(id, crossing);
        checkArrival(crossing, 20);
    }

    private void checkArrival(Crossing c, int remaining) {
        AsyncHandler.syncAtEntityLater(c.player, () -> {
            UUID id = c.player.getUniqueId();
            if (crossings.get(id) != c) return;
            confirm(c.player);
            if (crossings.get(id) != c) return;
            if (remaining > 1 && current(c.player) && c.player.getWorld() == c.from.getWorld())
                checkArrival(c, remaining - 1);
            else crossings.remove(id, c);
        }, 1);
    }

    public void confirm(Player p) {
        Route r = route;
        if (r == null || !current(p)) return;
        visit(p, r);
        UUID id = p.getUniqueId();
        Crossing c = crossings.get(id);
        if (c == null || c.player != p || c.to.getWorld() != p.getWorld()
                || !crossings.remove(id, c) || !r.equals(c.route)) return;
        if (!r.city(p.getWorld())) return;
        var data = p.getPersistentDataContainer();
        if (nearArrival(c.to, p.getLocation())) data.set(BACK, STRING, encode(c.from));
        else data.remove(BACK);
    }

    // Only applied to a matching world and session, never to a candidate search.
    // Allow a short step and one block of vertical correction on the first observation.
    private static boolean nearArrival(Location expected, Location actual) {
        double dx = expected.getX() - actual.getX(), dz = expected.getZ() - actual.getZ();
        return expected.getWorld() == actual.getWorld() && dx * dx + dz * dz <= 0.25
                && Math.abs(expected.getY() - actual.getY()) <= 1.0;
    }

    private static String encode(Location loc) {
        return loc.getWorld().getUID() + " " + loc.getWorld().getKey() + " " + loc.getX() + " "
                + loc.getY() + " " + loc.getZ() + " " + loc.getYaw() + " " + loc.getPitch();
    }

    private static Location decode(World world, String value) {
        String[] v = value.split(" ");
        if (v.length != 7 || !world.getUID().toString().equals(v[0])
                || !world.getKey().toString().equals(v[1])) return null;
        try {
            Location loc = new Location(world, Double.parseDouble(v[2]), Double.parseDouble(v[3]),
                    Double.parseDouble(v[4]), Float.parseFloat(v[5]), Float.parseFloat(v[6]));
            loc.checkFinite();
            if (Math.abs(loc.getX()) < 30000000 && Math.abs(loc.getZ()) < 30000000
                    && loc.getY() > world.getMinHeight() && loc.getY() < world.getMaxHeight() - 1) return loc;
        } catch (IllegalArgumentException ignored) {
            // Invalid or incompatible data is not permission to start over.
        }
        return null;
    }

    private World destination(Player p, String target) {
        Route r = route;
        if (!current(p)) return null;
        if (r == null || !r.city(p.getWorld()) || !r.survival.equals(target)) {
            p.sendMessage("请从主城的生存入口进入。");
            return null;
        }
        var plugin = BetterRTP.getInstance();
        World world = Bukkit.getWorld(target);
        if (world == null || !r.survival(world) || plugin.getRTP().getDisabledWorlds().contains(target)) {
            p.sendMessage("生存世界未加载或已禁用，请联系管理员。");
            return null;
        }
        if (HelperRTP.getActualWorld(p, world) != world) {
            p.sendMessage("生存入口的目标世界被重定向，请联系管理员。");
            return null;
        }
        if (plugin.getPInfo().getRtping().containsKey(p) || plugin.getRTP().getTeleport().isPending(p.getUniqueId())) {
            p.sendMessage("已有传送正在处理，请等待完成。");
            return null;
        }
        confirm(p);
        return world;
    }

    public void enter(Player p, String target) {
        World world = destination(p, target);
        if (world == null) return;
        Route r = route;
        dismiss(p);
        var data = p.getPersistentDataContainer();
        String back = data.get(BACK, STRING);
        if (back != null) {
            returnToSaved(p, r, world, back);
        } else if (("pending " + target).equals(data.get(START, STRING))) {
            HelperRTP.tp(p, Bukkit.getConsoleSender(), world, null, RTP_TYPE.FORCED, null, new First(r, world));
        } else {
            p.sendMessage("没有上次离开的位置，将按普通随机传送规则进入生存世界，费用和冷却照常计算。");
            random(p, r, world, null);
        }
    }

    private void returnToSaved(Player p, Route r, World world, String saved) {
        Location to = decode(world, saved);
        if (to == null) offer(p, r, saved, "上次位置与当前世界不匹配。");
        else new ReturnTrip(p, r, to, saved).start();
    }

    private void offer(Player p, Route r, String saved, String reason) {
        if (r != route || !current(p) || !r.city(p.getWorld()) || !saved.equals(p.getPersistentDataContainer().get(BACK, STRING))) return;
        UUID id = p.getUniqueId();
        ReturnDialog dialog = new ReturnDialog();
        Choice choice = new Choice(p, r, saved, dialog);
        Choice previous = choices.put(id, choice);
        if (previous != null) previous.dialog.close(true);
        // Let the originating menu or the previous dialog finish closing first.
        AsyncHandler.syncAtEntityLater(p, () -> {
            if (choices.get(id) != choice) return;
            if (r != route || !current(p) || !r.city(p.getWorld())
                    || !saved.equals(p.getPersistentDataContainer().get(BACK, STRING))) {
                choices.remove(id, choice);
                return;
            }
            dialog.show(p, reason, () -> {
                if (choices.remove(id, choice)) dialog.close(true);
            });
        }, 1);
    }

    public void choose(Player p, String action) {
        UUID id = p.getUniqueId();
        Choice choice = choices.get(id);
        if (choice == null || choice.player != p || choice.route != route || !current(p)) return;
        ReturnDialog.Option option = choice.dialog.resolve(action);
        if (option == null || !choices.remove(id, choice)) return;
        choice.dialog.close(false);
        if (option == ReturnDialog.Option.CANCEL) return;
        if (choice.dialog.expired()) {
            p.sendMessage("此选项已失效，请重新点击生存入口。");
            return;
        }
        World world = destination(p, choice.route.survival);
        if (world == null) return;
        if (!choice.saved.equals(p.getPersistentDataContainer().get(BACK, STRING))) {
            p.sendMessage("返回位置已改变，请重新点击生存入口。");
            return;
        }
        if (option == ReturnDialog.Option.RETRY) {
            // Never fall through to a paid trip, even if the return fails again.
            returnToSaved(p, choice.route, world, choice.saved);
        } else if (PermissionNode.USE.check(p)) {
            random(p, choice.route, world, choice.saved);
        } else {
            offer(p, choice.route, choice.saved, "你没有随机传送权限。");
        }
    }

    private void random(Player p, Route r, World world, String saved) {
        HelperRTP.tp(p, Bukkit.getConsoleSender(), world, null, RTP_TYPE.FORCED, null,
                new EntryRequest(r, world, saved));
    }

    // Use the ordinary RTP flags, but don't pull a player back after they left the city.
    public class EntryRequest extends RTP_PlayerInfo {
        final Route initial;
        final World world;
        private final String saved;
        EntryRequest(Route initial, World world, String saved) {
            this.initial = initial;
            this.world = world;
            this.saved = saved;
        }

        boolean ready(Player p, World target) {
            return initial == route && current(p) && initial.city(p.getWorld()) && target == world
                    && Objects.equals(saved, p.getPersistentDataContainer().get(BACK, STRING));
        }

        public void rejected(Player p, RTP_ERROR_REQUEST_REASON reason) {
            if (saved == null || !ready(p, world)) return;
            offer(p, initial, saved, switch (reason) {
                case PRICE_ECONOMY -> "余额不足，暂时无法随机传送。";
                case PRICE_HUNGER -> "饥饿值不足，暂时无法随机传送。";
                case COOLDOWN -> "随机传送冷却尚未就绪，请稍后再试。";
                case NO_PERMISSION -> "你没有在此世界随机传送的权限。";
                case WORLD_DISABLED -> "该世界已关闭随机传送。";
                case IS_RTPING -> "已有传送正在处理，请稍后再试。";
            });
        }

        void failed(Player p) {
            if (saved != null && ready(p, world)) {
                offer(p, initial, saved, "随机传送未完成，请稍后再试。");
                return;
            }
            if (current(p) && initial == route && initial.city(p.getWorld()))
                p.sendMessage("未能完成生存传送，请稍后重新点击入口。");
        }
    }

    final class First extends EntryRequest {
        First(Route initial, World world) { super(initial, world, null); }

        @Override boolean ready(Player p, World target) {
            return super.ready(p, target)
                    && ("pending " + initial.survival).equals(p.getPersistentDataContainer().get(START, STRING));
        }

        boolean landed(Player p, Location to, Location observed) {
            if (!current(p) || p.getWorld() != world || to.getWorld() != world) return false;
            Location actual = observed == null ? p.getLocation() : observed;
            if (!nearArrival(to, actual) || actual.getBlockX() != to.getBlockX()
                    || actual.getBlockY() != to.getBlockY() || actual.getBlockZ() != to.getBlockZ()) return false;
            var data = p.getPersistentDataContainer();
            String point = encode(actual);
            data.set(START, STRING, "arrived " + point);
            try {
                // getRespawnLocation(false) alone cannot distinguish a missing dimension
                // from no binding. Inspect the raw config before overwriting anything.
                Object handle = p.getClass().getMethod("getHandle").invoke(p);
                if (handle.getClass().getMethod("getRespawnConfig").invoke(handle) != null) return true;
                p.setRespawnLocation(actual, true);
                Location read = p.getRespawnLocation(false);
                if (read != null && read.getWorld() == world
                        && read.getBlockX() == actual.getBlockX()
                        && read.getBlockY() == actual.getBlockY()
                        && read.getBlockZ() == actual.getBlockZ()) {
                    data.set(START, STRING, "bound " + point);
                    return true;
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                BetterRTP.getInstance().getLogger().warning("Cannot verify personal spawn for " + p.getUniqueId() + ": " + error);
            }
            p.sendMessage("已进入生存世界，未能确认个人重生点，请用床设置。");
            return true;
        }
    }

    private final class ReturnTrip {
        final Player player;
        final UUID id;
        final Route initial;
        final Location to;
        final String saved;
        TaskHandle timeout;

        ReturnTrip(Player p, Route initial, Location to, String saved) {
            player = p;
            id = p.getUniqueId();
            this.initial = initial;
            this.to = to;
            this.saved = saved;
        }

        void start() {
            if (returns.putIfAbsent(id, this) != null) return;
            BetterRTP.getInstance().getPInfo().getRtping().put(player, true);
            try {
                timeout = AsyncHandler.syncAtEntityLater(player, () -> finish(false), 600);
                to.getWorld().getChunkAtAsync(to.getBlockX() >> 4, to.getBlockZ() >> 4, false)
                        .whenComplete((chunk, error) -> {
                            if (returns.get(id) != this) return;
                            if (chunk == null || error != null) complete(false);
                            else AsyncHandler.syncAtLocation(to, this::inspect);
                        });
            } catch (RuntimeException error) {
                finish(false);
            }
        }

        void inspect() {
            if (returns.get(id) != this) return;
            try {
                if (ReturnSafety.allowed(id, to)) {
                    AsyncHandler.teleportAsync(player, to, () -> returns.get(id) == this && initial.equals(route)
                            && current(player) && initial.city(player.getWorld())
                            && saved.equals(player.getPersistentDataContainer().get(BACK, STRING)))
                            .whenComplete((ok, error) -> complete(Boolean.TRUE.equals(ok)));
                    return;
                }
            } catch (RuntimeException | LinkageError error) {
                BetterRTP.getInstance().getLogger().warning("Cannot verify return for " + id + ": " + error);
            }
            complete(false);
        }

        void complete(boolean ok) {
            if (returns.get(id) == this) AsyncHandler.syncAtEntity(player, () -> finish(ok));
        }

        boolean release() {
            if (!returns.remove(id, this)) return false;
            BetterRTP.getInstance().getPInfo().getRtping().remove(player);
            if (timeout != null) timeout.cancel();
            return true;
        }

        void finish(boolean ok) {
            if (!release() || !current(player)) return;
            if (ok && player.getWorld() == to.getWorld()) {
                var data = player.getPersistentDataContainer();
                if (saved.equals(data.get(BACK, STRING))) data.remove(BACK);
                if (nearArrival(to, player.getLocation())) return;
            }
            offer(player, initial, saved, "无法安全返回上次位置，请检查落点和通行权限。");
        }
    }
}
