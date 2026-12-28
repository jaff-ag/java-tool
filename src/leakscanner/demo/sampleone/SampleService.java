package leakscanner.demo.sampleone;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/** Test data for leakscanner.LeakScanner. The comment above each method says what the scanner should report. */
public class SampleService {

    private final DataSource ds;
    private Connection cached;

    public SampleService(DataSource ds) {
        this.ds = ds;
    }

    // ===== LEAKS =====

    // EXPECT: HIGH (conn), MEDIUM (ps), LOW (rs) - nothing is closed
    public String findName(int id) throws SQLException {
        Connection conn = ds.getConnection();
        PreparedStatement ps = conn.prepareStatement("SELECT name FROM users WHERE id = ?");
        ps.setInt(1, id);
        ResultSet rs = ps.executeQuery();
        return rs.next() ? rs.getString(1) : null;
    }

    // EXPECT: HIGH (conn), MEDIUM (ps) - close() is skipped if an exception occurs
    public void updateName(int id, String name) throws SQLException {
        Connection conn = ds.getConnection();
        PreparedStatement ps = conn.prepareStatement("UPDATE users SET name = ? WHERE id = ?");
        ps.setString(1, name);
        ps.setInt(2, id);
        ps.executeUpdate();
        ps.close();
        conn.close();
    }

    // EXPECT: HIGH - the connection is never assigned, so only the statement gets closed
    public void deleteAll() throws SQLException {
        try (Statement st = ds.getConnection().createStatement()) {
            st.executeUpdate("DELETE FROM users");
        }
    }

    // EXPECT: HIGH - early return skips close()
    public boolean exists(int id) throws SQLException {
        Connection conn = ds.getConnection();
        if (id <= 0) {
            return false;
        }
        conn.close();
        return true;
    }

    // ===== SAFE (no report expected) =====

    public int countUsers() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    public void ping() throws SQLException {
        Connection conn = null;
        try {
            conn = ds.getConnection();
            conn.isValid(1);
        } finally {
            if (conn != null) {
                conn.close();
            }
        }
    }

    // ===== NEEDS REVIEW =====

    // EXPECT: REVIEW - the caller must close it
    public Connection openConnectionForCaller() throws SQLException {
        return ds.getConnection();
    }

    // EXPECT: REVIEW - stored in a field
    public void cacheConnection() throws SQLException {
        cached = ds.getConnection();
    }
}