package me.SuperRonanCraft.BetterRTP.player.commands.types;

import java.util.List;
import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.player.commands.RTPCommand;
import me.SuperRonanCraft.BetterRTP.references.PermissionNode;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

public final class CmdEnter implements RTPCommand {
    public String getName() { return "enter"; }
    public @NotNull PermissionNode permission() { return PermissionNode.RTP_OTHER; }
    public List<String> tabComplete(CommandSender sender, String[] args) { return List.of(); }

    public void execute(CommandSender sender, String label, String[] args) {
        if (sender != Bukkit.getConsoleSender() || args.length != 3) {
            sender.sendMessage("仅限控制台使用 rtp enter <在线玩家名> <生存世界>");
            return;
        }
        Player player = Bukkit.getPlayerExact(args[1]);
        if (player == null || !player.getName().equals(args[1])) {
            sender.sendMessage("请指定准确的在线玩家名。");
            return;
        }
        var entry = BetterRTP.getInstance().getRTP().getEntry();
        AsyncHandler.syncAtEntity(player, () -> entry.enter(player, args[2]));
    }
}
