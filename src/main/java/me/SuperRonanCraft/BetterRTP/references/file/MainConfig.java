package me.SuperRonanCraft.BetterRTP.references.file;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Stage config.yml separately. No reference to a candidate escapes before validation and commit. */
final class MainConfig {
    private static final String LANDING = "NewcomerLanding";
    private static final String BIOMES = "ExcludedBiomes";
    private static final Pattern ID = Pattern.compile("[a-z0-9._-]+:[a-z0-9._/-]+");

    static YamlConfiguration read(FileData source, boolean first) throws IOException, InvalidConfigurationException {
        var plugin = source.plugin();
        var log = plugin.getLogger();
        var file = source.getFile().toPath();
        var defaults = new YamlConfiguration();
        try (var in = plugin.getResource(source.fileName())) {
            if (in == null) throw new IOException("Missing bundled config.yml");
            defaults.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        var bundled = biomeIds(defaults.get(LANDING + "." + BIOMES));
        if (bundled.isEmpty()) throw new IOException("Empty bundled newcomer biome protection");

        var config = new YamlConfiguration();
        if (first && Files.notExists(file)) {
            plugin.saveResource(source.fileName(), false);
        }
        // If the YAML itself is unreadable we cannot guess the server's other settings.
        config.load(file.toFile());
        try {
            Object existing = config.get(LANDING, null);
            if (existing != null && !(existing instanceof ConfigurationSection))
                throw new IOException("NewcomerLanding must be a configuration section");
            var old = (ConfigurationSection) existing;
            Path backup = old == null ? null : migrateBiomes(old, file, defaults);
            upgradeTime(old, defaults, log);
            applyDefaults(config, defaults);
            save(config, file);
            if (backup != null) log.info("Updated newcomer biome exclusions to v3. Backup: " + backup);
        } catch (IOException error) {
            if (!first) throw error;
            // No known-good snapshot on cold start. Keep the server's worlds and other
            // settings. Never save a fallback over the administrator's input.
            if (!config.isConfigurationSection(LANDING)) config.createSection(LANDING);
            // A failed backup or atomic replacement must not discard extra valid exclusions.
            Object original = config.get(LANDING + "." + BIOMES, null);
            if (original instanceof List<?> entries)
                for (Object value : entries)
                    if (value instanceof String id && ID.matcher(id).matches()) bundled.add(id);
            config.set(LANDING + "." + BIOMES, new ArrayList<>(bundled));
            config.set(LANDING + ".ExcludedBiomesVersion", defaults.getInt(LANDING + ".ExcludedBiomesVersion"));
            applyDefaults(config, defaults);
            log.log(java.util.logging.Level.SEVERE, "Could not load or save config.yml. 首次启动临时使用内置新人群系保护及有效自定义项（"
                    + bundled.size() + " 项），未覆盖原文件。请检查配置及写入权限，修正后 /rtp reload。", error);
        }
        return config;
    }

    private static LinkedHashSet<String> biomeIds(Object value) throws IOException {
        if (!(value instanceof List<?> entries))
            throw new IOException("NewcomerLanding.ExcludedBiomes must be a list");
        var ids = new LinkedHashSet<String>();
        for (Object entry : entries) {
            if (!(entry instanceof String id) || !ID.matcher(id).matches())
                throw new IOException("NewcomerLanding.ExcludedBiomes must contain only namespace:path biome IDs");
            ids.add(id);
        }
        return ids;
    }

    private static Path migrateBiomes(ConfigurationSection section, Path file, YamlConfiguration defaults) throws IOException {
        Object version = section.get("ExcludedBiomesVersion", 1);
        if (!(version instanceof Integer from) || from < 1)
            throw new IOException("NewcomerLanding.ExcludedBiomesVersion must be a positive integer");
        // A versioned list must actually be present. [] is an explicit, valid choice.
        Object existing = section.get(BIOMES, null);
        if (existing == null && !section.contains("ExcludedBiomesVersion", true))
            existing = defaults.get(LANDING + "." + BIOMES);
        var ids = biomeIds(existing);
        if (from >= 3) return null;
        // Preserve deliberate removals from earlier revisions.
        if (from < 2) ids.addAll(List.of(
                "minecraft:badlands",
                "minecraft:eroded_badlands",
                "minecraft:wooded_badlands",
                "terralith:white_mesa",
                "terralith:savanna_badlands",
                "minecraft:grove",
                "terralith:emerald_peaks",
                "terralith:scarlet_mountains",
                "terralith:cold_shrubland",
                "terralith:rocky_shrubland",
                "terralith:gravel_desert",
                "terralith:red_oasis",
                "terralith:bryce_canyon",
                "terralith:painted_mountains"));
        ids.addAll(List.of(
                "minecraft:desert",
                "terralith:ancient_sands",
                "terralith:desert_canyon",
                "terralith:desert_oasis",
                "terralith:desert_spires",
                "terralith:lush_desert",
                "terralith:sandstone_valley",
                "terralith:warped_mesa"));
        var backup = file.resolveSibling(file.getFileName() + ".before-biomes-v3.bak");
        if (Files.exists(backup))
            backup = backup.resolveSibling(backup.getFileName() + "." + System.currentTimeMillis());
        Files.copy(file, backup);
        section.set("ExcludedBiomes", new ArrayList<>(ids));
        section.set("ExcludedBiomesVersion", 3);
        section.setComments("ExcludedBiomesVersion", defaults.getComments("NewcomerLanding.ExcludedBiomesVersion"));
        return backup;
    }

    private static void upgradeTime(ConfigurationSection old, YamlConfiguration defaults, Logger log) {
        if (old != null && !old.contains("LimitSeconds", true)
                && (old.contains("NormalSeconds", true) || old.contains("StrictSeconds", true))) {
            long upper = old.getLong("NormalSeconds", 36000);
            long limit = upper != 36000 && upper >= 0 ? upper : 72000;
            old.set("LimitSeconds", limit);
            for (String key : List.of("StrictSeconds", "NormalSeconds"))
                if (old.contains(key, true))
                    old.setComments(key, List.of(" 仅供回退到 -3 使用，当前版本忽略此值。"));
            old.setComments("ExcludedBiomes", defaults.getComments("NewcomerLanding.ExcludedBiomes"));
            old.setComments("LimitSeconds", defaults.getComments("NewcomerLanding.LimitSeconds"));
            log.warning("NewcomerLanding migrated to LimitSeconds=" + limit
                    + ". StrictSeconds and NormalSeconds retained for rollback only. "
                    + "Trees are now preferred for all newcomers.");
        }
    }

    private static void applyDefaults(YamlConfiguration config, YamlConfiguration defaults) {
        for (String key : defaults.getKeys(true)) {
            if ((key.equals("NewcomerLanding") || key.startsWith("NewcomerLanding."))
                    && !config.contains(key, true)) {
                if (defaults.isConfigurationSection(key))
                    config.createSection(key);
                else
                    config.set(key, defaults.get(key));
                config.setComments(key, defaults.getComments(key));
            }
        }
        config.setDefaults(defaults);
        config.options().copyDefaults(true);
    }

    private static void save(YamlConfiguration config, Path target) throws IOException {
        Path temp = Files.createTempFile(target.toAbsolutePath().getParent(), "config-biomes-", ".tmp");
        try {
            Files.writeString(temp, config.saveToString());
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
