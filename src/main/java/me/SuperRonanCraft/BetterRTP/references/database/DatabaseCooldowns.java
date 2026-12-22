package me.SuperRonanCraft.BetterRTP.references.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

import org.bukkit.World;

import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.CooldownData;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;

public class DatabaseCooldowns extends SQLite {

    private static final String SHARED_TABLE = "BetterRTP_WorldCooldowns_v1";
    private static final String CREATE_SHARED_TABLE = "CREATE TABLE IF NOT EXISTS " + SHARED_TABLE
            + " (uuid TEXT NOT NULL, world_name TEXT COLLATE NOCASE NOT NULL, date INTEGER NOT NULL,"
            + " PRIMARY KEY (uuid, world_name))";
    private static final String SHARED_KEY = " WHERE uuid = ? COLLATE BINARY AND world_name = ? COLLATE NOCASE";
    private static final Set<String> RESERVED_TABLES = Set.of("players", "queue", "chunkdata",
            foldIdentifier(SHARED_TABLE));
    private static final Map<String, Column> SHARED_COLUMNS = Map.of(
            "uuid", new Column("TEXT", 1, true, false),
            "world_name", new Column("TEXT", 2, true, false),
            "date", new Column("INTEGER", 0, true, false));
    private static final int SQLITE_BUSY = 5;
    private static final int SQLITE_LOCKED = 6;

    private volatile Set<String> legacyTables;
    private boolean retryScheduled;

    public DatabaseCooldowns() {
        super(DATABASE_TYPE.COOLDOWN);
    }

    @Override
    public List<String> getTables() {
        return enabled() ? List.of(SHARED_TABLE) : List.of();
    }

    @Override
    public boolean isLoaded() {
        return !enabled() || legacyTables != null;
    }

    // DatabaseHandler calls this from its async initialization task.
    @Override
    public synchronized void load() {
        legacyTables = null;
        initializeStorage(true);
    }

    private synchronized void retryInitialization() {
        retryScheduled = false;
        initializeStorage(false);
    }

    private void initializeStorage(boolean firstAttempt) {
        if (!enabled() || legacyTables != null) return;
        try (Connection connection = openConnection()) {
            prepareStorage(connection);
        } catch (SQLException ex) {
            int primaryCode = ex.getErrorCode() & 0xff;
            boolean locked = primaryCode == SQLITE_BUSY || primaryCode == SQLITE_LOCKED;
            if (firstAttempt || !locked) logFailure("initialize " + SHARED_TABLE, ex);
            if (locked && !retryScheduled) {
                retryScheduled = true;
                AsyncHandler.asyncLater(this::retryInitialization, 20L);
            }
        }
    }

    @Override
    public void initialize() {
        load();
    }

    public enum COLUMNS {
        UUID("uuid", "varchar(32) PRIMARY KEY"),
        COOLDOWN_DATE("date", "long");

        public final String name;
        public final String type;

        COLUMNS(String name, String type) {
            this.name = name;
            this.type = type;
        }
    }

    public CooldownData getCooldown(UUID uuid, World world) {
        try {
            return readCooldown(uuid, world);
        } catch (SQLException ex) {
            logFailure("read cooldown for " + world.getName(), ex);
            return null;
        }
    }

    // Login must distinguish an absent row from an unsuccessful query.
    public CooldownData readCooldown(UUID uuid, World world) throws SQLException {
        String name = world.getName();
        if (!allowsWorld(name)) return null;
        try (Connection connection = openConnection()) {
            boolean legacy = usesLegacyTable(connection, name);
            String sql = legacy
                    ? "SELECT " + (hasLegacyDate(connection, name) ? "date" : "NULL")
                            + " FROM " + quoteIdentifier(name) + " WHERE uuid = ?"
                    : "SELECT date FROM " + SHARED_TABLE + SHARED_KEY;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, uuid.toString());
                if (!legacy) statement.setString(2, name);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? new CooldownData(uuid, rows.getLong(1)) : null;
                }
            }
        }
    }

    public void setCooldown(World world, CooldownData data) {
        String name = world.getName();
        if (!allowsWorld(name)) return;
        try (Connection connection = openConnection()) {
            writeWorld(connection, data.getUuid(), name, data.getTime());
        } catch (SQLException ex) {
            logFailure("save cooldown for " + name, ex);
        }
    }

    public void removePlayer(UUID uuid, World world) {
        String name = world.getName();
        if (!allowsWorld(name)) return;
        try (Connection connection = openConnection()) {
            writeWorld(connection, uuid, name, null);
        } catch (SQLException ex) {
            logFailure("delete cooldown for " + name, ex);
        }
    }

    // The caller owns the connection and transaction. A null date is an explicit deletion.
    private void writeWorld(Connection connection, UUID id, String name, Long date) throws SQLException {
        boolean legacy = usesLegacyTable(connection, name);
        if (legacy && !hasLegacyDate(connection, name) && date != null)
            addLegacyDate(connection, name);
        String sql;
        if (date == null)
            sql = legacy ? "DELETE FROM " + quoteIdentifier(name) + " WHERE uuid = ?"
                    : "DELETE FROM " + SHARED_TABLE + SHARED_KEY;
        else
            sql = legacy ? "INSERT OR REPLACE INTO " + quoteIdentifier(name) + " (uuid, date) VALUES (?, ?)"
                    : "INSERT INTO " + SHARED_TABLE + " (uuid, date, world_name) VALUES (?, ?, ?)"
                        + " ON CONFLICT (uuid COLLATE BINARY, world_name COLLATE NOCASE)"
                        + " DO UPDATE SET date = excluded.date";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id.toString());
            if (date != null) statement.setLong(2, date);
            if (!legacy) statement.setString(date == null ? 2 : 3, name);
            statement.executeUpdate();
        }
    }

    void commit(List<CooldownStore.Change> batch) throws SQLException {
        try (Connection db = openConnection()) {
            try (Statement control = db.createStatement()) {
                control.execute("PRAGMA busy_timeout = 200");
            }
            db.setAutoCommit(false);
            try (PreparedStatement player = db.prepareStatement(
                    "INSERT OR REPLACE INTO Players(uuid,count,last_rtp_date) VALUES(?,?,?)")) {
                for (CooldownStore.Change change : batch) {
                    player.setString(1, change.id().toString());
                    player.setInt(2, change.count());
                    player.setLong(3, change.time());
                    player.executeUpdate();
                    if (change.world() != null)
                        writeWorld(db, change.id(), change.world(), change.date());
                }
                db.commit();
            } catch (SQLException | RuntimeException ex) {
                try { db.rollback(); } catch (SQLException rollback) { ex.addSuppressed(rollback); }
                throw ex;
            }
        }
    }

    private static boolean enabled() {
        var cooldowns = BetterRTP.getInstance().getCooldowns();
        return cooldowns.isEnabled() && cooldowns.isCooldownByWorld();
    }

    public static boolean allowsWorld(String name) {
        List<String> disabled = BetterRTP.getInstance().getRTP().getDisabledWorlds();
        return enabled() && (disabled == null || !disabled.contains(name));
    }

    private Connection openConnection() throws SQLException {
        Connection connection = getSQLConnection();
        if (connection == null) throw new SQLException("Cannot open the BetterRTP SQLite database");
        return connection;
    }

    private boolean usesLegacyTable(Connection connection, String name) throws SQLException {
        Set<String> tables = legacyTables;
        if (tables == null) tables = prepareStorage(connection);
        return tables.contains(foldIdentifier(name));
    }

    private synchronized Set<String> prepareStorage(Connection connection) throws SQLException {
        if (legacyTables != null) return legacyTables;
        Set<String> names = new HashSet<>();
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(CREATE_SHARED_TABLE);
            if (!readColumns(connection, SHARED_TABLE).equals(SHARED_COLUMNS)
                    || !hasSharedPrimaryKey(connection)) {
                throw new SQLException("Unexpected table schema for " + SHARED_TABLE
                        + ". Existing data was left in place.");
            }
            try (ResultSet rows = statement.executeQuery("SELECT name FROM main.sqlite_schema WHERE type = 'table'")) {
                while (rows.next()) {
                    String name = foldIdentifier(rows.getString(1));
                    if (!name.startsWith("sqlite_") && !RESERVED_TABLES.contains(name)) names.add(name);
                }
            }
        }
        legacyTables = Set.copyOf(names);
        return legacyTables;
    }

    private static Map<String, Column> readColumns(Connection connection, String table) throws SQLException {
        Map<String, Column> columns = new HashMap<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA main.table_xinfo(" + quoteIdentifier(table) + ")")) {
            while (rows.next()) {
                String type = rows.getString("type").toUpperCase(Locale.ROOT);
                columns.put(foldIdentifier(rows.getString("name")), new Column(type, rows.getInt("pk"),
                        rows.getInt("notnull") != 0, rows.getInt("hidden") != 0));
            }
        }
        return columns;
    }

    private static boolean hasSharedPrimaryKey(Connection connection) throws SQLException {
        String sql = """
                SELECT column_info.name, column_info.coll
                FROM pragma_index_list(?) AS index_info
                JOIN pragma_index_xinfo(index_info.name) AS column_info
                WHERE index_info.origin = 'pk' AND column_info.key = 1
                """;
        Map<String, String> collations = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, SHARED_TABLE);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    collations.put(foldIdentifier(rows.getString(1)), rows.getString(2).toUpperCase(Locale.ROOT));
                }
            }
        }
        return collations.equals(Map.of("uuid", "BINARY", "world_name", "NOCASE"));
    }

    private static boolean hasLegacyDate(Connection connection, String name) throws SQLException {
        Map<String, Column> columns = readColumns(connection, name);
        Column uuid = columns.get("uuid");
        Column date = columns.get("date");
        if (uuid == null || uuid.primaryKey() != 1 || uuid.hidden()
                || columns.size() != (date == null ? 1 : 2)
                || (date != null && (date.primaryKey() != 0 || date.hidden()))) {
            throw new SQLException("Unrecognized legacy cooldown schema: " + name);
        }
        return date != null;
    }

    private synchronized void addLegacyDate(Connection connection, String name) throws SQLException {
        if (hasLegacyDate(connection, name)) return;
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE " + quoteIdentifier(name) + " ADD COLUMN date long");
        }
    }

    // SQLite folds only ASCII A-Z when matching table identifiers.
    private static String foldIdentifier(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            result.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
        }
        return result.toString();
    }

    private static void logFailure(String action, SQLException ex) {
        BetterRTP.getInstance().getLogger().log(Level.SEVERE, "World cooldown SQLite operation failed: " + action, ex);
    }

    private record Column(String type, int primaryKey, boolean notNull, boolean hidden) {
    }
}
