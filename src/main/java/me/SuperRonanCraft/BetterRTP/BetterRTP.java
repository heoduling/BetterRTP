package me.SuperRonanCraft.BetterRTP;

import lombok.Getter;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.OwnerTime;
import me.SuperRonanCraft.BetterRTP.references.depends.regionPlugins.LandsBuffer;
import me.SuperRonanCraft.BetterRTP.references.depends.regionPlugins.REGIONPLUGINS;
import me.SuperRonanCraft.BetterRTP.player.PlayerInfo;
import me.SuperRonanCraft.BetterRTP.player.commands.Commands;
import me.SuperRonanCraft.BetterRTP.player.events.EventListener;
import me.SuperRonanCraft.BetterRTP.player.rtp.RTP;
import me.SuperRonanCraft.BetterRTP.references.Permissions;
import me.SuperRonanCraft.BetterRTP.references.RTPLogger;
import me.SuperRonanCraft.BetterRTP.references.WarningHandler;
import me.SuperRonanCraft.BetterRTP.references.database.DatabaseHandler;
import me.SuperRonanCraft.BetterRTP.references.depends.DepEconomy;
import me.SuperRonanCraft.BetterRTP.references.depends.DepPlaceholderAPI;
import me.SuperRonanCraft.BetterRTP.references.file.Files;
import me.SuperRonanCraft.BetterRTP.references.invs.RTPInventories;
import me.SuperRonanCraft.BetterRTP.references.messages.Message_RTP;
import me.SuperRonanCraft.BetterRTP.references.messages.MessagesCore;
import me.SuperRonanCraft.BetterRTP.references.player.playerdata.PlayerDataManager;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.CooldownHandler;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.QueueHandler;
import me.SuperRonanCraft.BetterRTP.references.settings.Settings;
import me.SuperRonanCraft.BetterRTP.references.web.Metrics;
import me.SuperRonanCraft.BetterRTP.references.web.Updater;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.help.GenericCommandHelpTopic;
import org.bukkit.command.FormattedCommandAlias;
import org.bukkit.help.HelpTopic;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.List;

public class BetterRTP extends JavaPlugin {
    @Getter private final Permissions perms = new Permissions();
    @Getter private final DepEconomy eco = new DepEconomy();
    @Getter private final Commands cmd = new Commands(this);
    @Getter private final RTP RTP = new RTP();
    private final EventListener listener = new EventListener();
    @Getter private static BetterRTP instance;
    @Getter private final Files files = new Files();
    @Getter private final RTPInventories invs = new RTPInventories();
    @Getter private final PlayerInfo pInfo = new PlayerInfo();
    @Getter private final PlayerDataManager playerDataManager = new PlayerDataManager();
    @Getter private final Settings settings = new Settings();
    @Getter private final CooldownHandler cooldowns = new CooldownHandler();
    @Getter private final QueueHandler queue = new QueueHandler();
    @Getter private final DatabaseHandler databaseHandler = new DatabaseHandler();
    @Getter private final WarningHandler warningHandler = new WarningHandler();
    @Getter private boolean PlaceholderAPI;
    @Getter private final RTPLogger rtpLogger = new RTPLogger();

    @Getter private OwnerTime ownerTime;
    @Getter private volatile LandsBuffer landsBuffer;
    private Metrics metrics;
    private Runnable removeExpansion;

    @Override
    public void onEnable() {
        instance = this;
        AsyncHandler.initialize();
        ownerTime = new OwnerTime(this);
        registerDependencies();
        if (!loadAll(false)) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        new Updater(this);
        metrics = new Metrics(this);
        registerCommandHelp();
        listener.registerEvents(this);
        queue.registerEvents(this);
        try {
            DepPlaceholderAPI expansion = new DepPlaceholderAPI();
            if (expansion.register())
                removeExpansion = expansion::unregister;
        } catch (NoClassDefFoundError e) {
            //No placeholder api :(
        }
    }

    // Help entries outlive the plugin. A core-owned description keeps the old PluginCommand
    // and its class loader out of the help index. Never insert this descriptor into the command map.
    private void registerCommandHelp() {
        PluginCommand command = getCommand("betterrtp");
        if (command == null || command.getPlugin() != this)
            return;
        HelpTopic existing = Bukkit.getHelpMap().getHelpTopic("/" + command.getLabel());
        if (existing != null) {
            // Only replace our own disabled command's stale generic help on upgrades.
            if (!(existing instanceof GenericCommandHelpTopic) || existing.canSee(Bukkit.getConsoleSender()))
                return;
            Bukkit.getHelpMap().getHelpTopics().remove(existing);
        }
        FormattedCommandAlias description = new FormattedCommandAlias(command.getLabel(), new String[0]);
        description.setDescription(command.getDescription());
        description.setUsage(command.getUsage());
        description.setPermission(command.getPermission());
        description.setAliases(List.copyOf(command.getAliases()));
        // GenericCommandHelpTopic.canSee checks isRegistered. Command.register only associates
        // the descriptor with the map. CommandMap.register would change actual command routing.
        description.register(Bukkit.getCommandMap());
        Bukkit.getHelpMap().addTopic(new GenericCommandHelpTopic(description));
    }

    @Override
    public void onDisable() {
        RTP.getTeleport().close();
        RTP.getEntry().close();
        cooldowns.close();
        RTP.getGroups().clear();
        if (ownerTime != null) ownerTime.clear();
        if (landsBuffer != null) landsBuffer.close();
        if (metrics != null)
            metrics.close();
        if (removeExpansion != null && Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            removeExpansion.run();
            removeExpansion = null;
        }
        invs.closeAll();
        queue.unload();
        rtpLogger.unload();
        pInfo.unloadAll();
        playerDataManager.clear();
        AsyncHandler.cancelAll();
    }

    private void registerDependencies() {
        PlaceholderAPI = Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI");
    }

    @Override
    public boolean onCommand(CommandSender sendi, Command cmd, String label, String[] args) {
        try {
            this.cmd.commandExecuted(sendi, label, args);
        } catch (NullPointerException e) {
            e.printStackTrace();
            Message_RTP.sms(sendi, "&cERROR &7Seems like your Administrator did not update their language file!");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return this.cmd.onTabComplete(sender, args);
    }

    public void reload(CommandSender sendi) {
        if (loadAll(true)) MessagesCore.RELOAD.send(sendi);
        else sendi.sendMessage("BetterRTP 重载失败，保留上次生效的配置。请检查 config.yml 和控制台错误。");
    }

    //(Re)Load all plugin systems/files/cache
    private boolean loadAll(boolean reloading) {
        if (!files.tryLoadAll()) return false;
        if (reloading) invs.closeAll();
        playerDataManager.clear();
        settings.load();
        cooldowns.load();
        databaseHandler.load();
        rtpLogger.setup(this);
        invs.load();
        RTP.load();
        if (REGIONPLUGINS.LANDS.isEnabled()) {
            if (landsBuffer == null || landsBuffer.isClosed()) landsBuffer = new LandsBuffer(this);
            var landing = RTP.getNewcomerLanding();
            landsBuffer.reload(landing.buffer() == 0 || landing.limit() == 0 ? java.util.Set.of() : landing.worlds());
        } else if (landsBuffer != null) {
            landsBuffer.close();
            landsBuffer = null;
        }
        cmd.load();
        listener.load();
        eco.load();
        perms.register();
        queue.load();
        return true;
    }

    public static void debug(String str) {
        getInstance().getLogger().info(str);
    }
}
