package me.SuperRonanCraft.BetterRTP.player.rtp;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import me.SuperRonanCraft.BetterRTP.versions.TaskHandle;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

/** One native, single-use prompt. No chat commands or global click callbacks. */
final class ReturnDialog {
    enum Option {
        RANDOM("random", "随机进入生存", NamedTextColor.GREEN),
        RETRY("retry", "重新尝试返回", NamedTextColor.AQUA),
        CANCEL("cancel", "取消", NamedTextColor.RED);

        final String id;
        final String label;
        final NamedTextColor color;

        Option(String id, String label, NamedTextColor color) {
            this.id = id;
            this.label = label;
            this.color = color;
        }
    }

    private final String prefix = "return/" + UUID.randomUUID() + "/";
    private final long issued = System.nanoTime();
    private TaskHandle expiry;
    private Watch watch;
    private boolean closed;

    private ActionButton button(Option option) {
        return ActionButton.create(Component.text(option.label, option.color), null, 130,
                DialogAction.customClick(Key.key("betterrtp", prefix + option.id), null));
    }

    synchronized void show(Player player, String reason, Runnable expire) {
        if (closed) return;
        Dialog dialog = Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(Component.text("暂时无法返回上次的位置", NamedTextColor.GOLD))
                        .canCloseWithEscape(true).pause(false).afterAction(DialogBase.DialogAfterAction.CLOSE)
                        .body(List.of(
                                DialogBody.plainMessage(Component.text(reason, NamedTextColor.RED)),
                                DialogBody.plainMessage(Component.text("随机传送按普通规则收费并计算冷却。")),
                                DialogBody.plainMessage(Component.text("重试免费。取消会保留原位置。请在 60 秒内选择。", NamedTextColor.GRAY))))
                        .build())
                .type(DialogType.multiAction(List.of(button(Option.RANDOM), button(Option.RETRY)),
                        button(Option.CANCEL), 2)));
        try {
            watch = new Watch(player, dialog);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            // Unsupported server internals: still allow the Paper dialog, never clear a foreign one.
            BetterRTP.getInstance().getLogger().warning("Cannot track return dialog for unload: " + error);
        }
        expiry = AsyncHandler.syncAtEntityLater(player, expire, 1200);
        player.showDialog(dialog);
    }

    synchronized Option resolve(String action) {
        if (closed || expiry == null || (watch != null && !watch.visible)) return null;
        for (Option option : Option.values()) if (action.equals(prefix + option.id)) return option;
        return null;
    }

    boolean expired() {
        return System.nanoTime() - issued >= TimeUnit.MINUTES.toNanos(1);
    }

    synchronized void close(boolean clear) {
        closed = true;
        if (expiry != null) expiry.cancel();
        if (watch != null) watch.detach(clear);
    }

    // Paper has no current-dialog getter. Observe packet order only while this prompt is pending.
    // Channel operations during disable must not access Bukkit players from the global thread.
    private static final class Watch extends ChannelOutboundHandlerAdapter {
        private final Channel channel;
        private final Object holder;
        private final Object clearPacket;
        private volatile boolean visible;

        Watch(Player player, Dialog dialog) throws ReflectiveOperationException {
            Object handle = player.getClass().getMethod("getHandle").invoke(player);
            Object listener = handle.getClass().getField("connection").get(handle);
            Object connection = listener.getClass().getField("connection").get(listener);
            channel = (Channel) connection.getClass().getField("channel").get(connection);
            holder = dialog.getClass().getMethod("bukkitToMinecraftHolder", Dialog.class).invoke(null, dialog);
            clearPacket = Class.forName("net.minecraft.network.protocol.common.ClientboundClearDialogPacket")
                    .getField("INSTANCE").get(null);
            channel.pipeline().addLast(this);
        }

        @Override public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            try {
                observe(message);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                visible = false;
            }
            context.write(message, promise);
        }

        private void observe(Object packet) throws ReflectiveOperationException {
            switch (packet.getClass().getSimpleName()) {
                case "ClientboundShowDialogPacket" ->
                        visible = packet.getClass().getMethod("dialog").invoke(packet) == holder;
                case "ClientboundClearDialogPacket", "ClientboundOpenScreenPacket" -> visible = false;
                case "ClientboundBundlePacket" -> {
                    for (Object part : (Iterable<?>) packet.getClass().getMethod("subPackets").invoke(packet))
                        observe(part);
                }
            }
        }

        void detach(boolean clear) {
            try {
                channel.eventLoop().execute(() -> {
                    try {
                        if (clear && visible && channel.isActive()) channel.writeAndFlush(clearPacket);
                    } finally {
                        if (channel.pipeline().context(this) != null) channel.pipeline().remove(this);
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // The connection has already shut down.
            }
        }
    }
}
