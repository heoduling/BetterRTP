package me.SuperRonanCraft.BetterRTP.references.depends;

import me.SuperRonanCraft.BetterRTP.references.PermissionNode;
import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.references.file.FileOther;
import me.SuperRonanCraft.BetterRTP.references.messages.MessagesCore;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.worlds.WorldPlayer;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.RegisteredServiceProvider;

public class DepEconomy {
    private Economy e;
    private int hunger = 0;
    private boolean checked = false;

    // Reserve Vault funds immediately before dispatch. Food is only consumed on arrival.
    public record Payment(int food, Runnable refund) {
        public void consumeFood(Player player) {
            if (food > 0) player.setFoodLevel(Math.max(0, player.getFoodLevel() - food));
        }
    }

    public Payment reserve(CommandSender sendi, WorldPlayer pWorld, java.util.UUID request) {
        check(false);
        Player player = pWorld.getPlayer();
        int food = hunger;
        if (food <= 0 || !pWorld.getPlayerInfo().isTakeHunger()
                || PermissionNode.BYPASS_HUNGER.check(player)
                || (player.getGameMode() != GameMode.SURVIVAL && player.getGameMode() != GameMode.ADVENTURE))
            food = 0;
        if (food > 0 && player.getFoodLevel() < food) {
            MessagesCore.FAILED_HUNGER.send(sendi);
            return null;
        }
        Economy provider = e;
        int price = pWorld.getPrice();
        if (provider == null || price == 0 || !pWorld.getPlayerInfo().isTakeMoney()
                || PermissionNode.BYPASS_ECONOMY.check(player))
            return new Payment(food, null);

        String reference = " request=" + request + " player=" + player.getUniqueId();
        var logger = BetterRTP.getInstance().getLogger();
        EconomyResponse result;
        try {
            result = provider.withdrawPlayer(player, price);
        } catch (RuntimeException error) {
            logger.log(java.util.logging.Level.SEVERE, "RTP withdrawal outcome unknown; reconcile amount=" + price + reference, error);
            MessagesCore.FAILED_PRICE.send(sendi, price);
            return null;
        }
        if (result == null || !result.transactionSuccess()) {
            if (result == null) logger.severe("Missing RTP withdrawal result; reconcile amount=" + price + reference);
            MessagesCore.FAILED_PRICE.send(sendi, price);
            return null;
        }
        // A few Vault implementations leave amount unset even on a successful debit.
        double amount = result.amount > 0 && Double.isFinite(result.amount) ? result.amount : price;
        return new Payment(food, () -> {
            String failure = "RTP refund failed; reconcile amount=" + amount + reference;
            try {
                EconomyResponse refund = provider.depositPlayer(player, amount);
                if (refund == null || !refund.transactionSuccess())
                    logger.severe(failure + " reason=" + (refund == null ? "missing response" : refund.errorMessage));
            } catch (RuntimeException error) {
                logger.log(java.util.logging.Level.SEVERE, failure, error);
            }
        });
    }

    public boolean charge(CommandSender sendi, WorldPlayer pWorld) {
        Payment payment = reserve(sendi, pWorld, java.util.UUID.randomUUID());
        if (payment == null) return false;
        payment.consumeFood(pWorld.getPlayer());
        return true;
    }

    public boolean hasBalance(WorldPlayer pWorld) {
        check(false);
        //Economy Stuff
        int price = pWorld.getPrice();
        if (e != null && price != 0 && !PermissionNode.BYPASS_ECONOMY.check(pWorld.getPlayer())) {
            try {
                return e.getBalance(pWorld.getPlayer()) >= price;
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        //Default value
        return true;
    }

    public boolean hasHunger(WorldPlayer pWorld) {
        check(false);
        Player player = pWorld.getPlayer();
        //Hunger Stuff
        if (hunger != 0
                && !PermissionNode.BYPASS_HUNGER.check(player)
                && (player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE)) {
            return player.getFoodLevel() >= hunger;
        }
        //Default value
        return true;
    }

    public void load() {
        check(true);
    }

    private void check(boolean force) {
        if (!checked || force)
            registerEconomy();
        if (BetterRTP.getInstance().getFiles().getType(FileOther.FILETYPE.ECO).getBoolean("Hunger.Enabled"))
            hunger = BetterRTP.getInstance().getFiles().getType(FileOther.FILETYPE.ECO).getInt("Hunger.Honches");
        else
            hunger = 0;
    }

    private void registerEconomy() {
        e = null;
        try {
            if (BetterRTP.getInstance().getFiles().getType(FileOther.FILETYPE.ECO).getBoolean("Economy.Enabled"))
                if (BetterRTP.getInstance().getServer().getPluginManager().isPluginEnabled("Vault")) {
                    RegisteredServiceProvider<Economy> rsp = BetterRTP.getInstance().getServer().getServicesManager().getRegistration(Economy.class);
                    e = rsp.getProvider();
                }
        } catch (NullPointerException e) {
            //
        }
        checked = true;
    }
}
