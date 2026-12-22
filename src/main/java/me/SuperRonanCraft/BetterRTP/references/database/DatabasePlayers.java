package me.SuperRonanCraft.BetterRTP.references.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;

import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.references.player.playerdata.PlayerData;

public class DatabasePlayers extends SQLite {

    public DatabasePlayers() {
        super(DATABASE_TYPE.PLAYERS);
    }

    @Override
    public List<String> getTables() {
        List<String> list = new ArrayList<>();
        list.add("Players");
        return list;
    }

    public enum COLUMNS {
        UUID("uuid", "varchar(32) PRIMARY KEY"),
        //COOLDOWN DATA
        COUNT("count", "long"),
        LAST_COOLDOWN_DATE("last_rtp_date", "long"),
        //USES("uses", "integer"),
        ;

        public final String name;
        public final String type;

        COLUMNS(String name, String type) {
            this.name = name;
            this.type = type;
        }
    }

    public void setupData(PlayerData data) {
        try {
            readData(data);
        } catch (SQLException ex) {
            BetterRTP.getInstance().getLogger().log(Level.SEVERE, Errors.sqlConnectionExecute(), ex);
        }
    }

    public void readData(PlayerData data) throws SQLException {
        try (Connection conn = getSQLConnection()) {
            if (conn == null) throw new SQLException("Cannot open the BetterRTP SQLite database");
            try (PreparedStatement ps = conn.prepareStatement("SELECT count,last_rtp_date FROM Players WHERE uuid = ?")) {
                ps.setString(1, data.player.getUniqueId().toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        data.setRtpCount(Math.toIntExact(rs.getLong(1)));
                        data.setGlobalCooldown(rs.getLong(2));
                    }
                }
            }
        }
    }

    // Explicit resets must be ordered with pending successful trips.
    public void setData(PlayerData data) {
        BetterRTP.getInstance().getCooldowns().savePlayer(data);
    }
}
