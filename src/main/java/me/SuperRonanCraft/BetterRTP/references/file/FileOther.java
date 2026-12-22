package me.SuperRonanCraft.BetterRTP.references.file;

import me.SuperRonanCraft.BetterRTP.BetterRTP;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class FileOther {

    List<FILETYPE> types = new ArrayList<>();

    boolean load() {
        if (!FILETYPE.CONFIG.loadMain()) return false;
        types.clear();
        for (FILETYPE type : FILETYPE.values()) {
            if (type != FILETYPE.CONFIG) type.load();
            types.add(type);
        }
        return true;
    }

    public enum FILETYPE implements FileData {
        CONFIG("config"),
        ECO("economy"),
        SIGNS("signs"),
        EFFECTS("effects"),
        LOCATIONS("locations"),
        PLACEHOLDERS("placeholders")
        ;

        private final String fileName;
        private volatile YamlConfiguration config = new YamlConfiguration();
        private boolean initialized;
        private final File file;

        FILETYPE(String str) {
            this.fileName = str + ".yml";
            this.file = new File(plugin().getDataFolder(), fileName);
        }

        @Override
        public Plugin plugin() {
            return BetterRTP.getInstance();
        }

        @Override
        public void load() {
            if (this == CONFIG) loadMain();
            else FileData.super.load();
        }

        private boolean loadMain() {
            try {
                config = MainConfig.read(this, !initialized);
                initialized = true;
                return true;
            } catch (Exception error) {
                String action = initialized ? "重载失败，保留上次生效的完整配置。" : "配置无法安全读取，停止启用 BetterRTP。";
                plugin().getLogger().log(java.util.logging.Level.SEVERE,
                        "Could not load or save config.yml. " + action, error);
                return false;
            }
        }

        //PUBLIC
        @Override
        public YamlConfiguration getConfig() {
            return config;
        }

        public File getFile() {
            return file;
        }

        @Override
        public String fileName() {
            return fileName;
        }
    }
}
