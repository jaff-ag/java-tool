package leakscanner.demo.sampletwo;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

public class Sample2Service {
    private final DataSource ds;

    public Sample2Service(DataSource ds) {
        this.ds = ds;
    }

    // SAFE
    public String getListEmployee() throws SQLException {
        Connection conn = null;
        try {
            conn = ds.getConnection();
        } catch (Exception e) {
            System.err.println(e.getMessage());
        } finally {
            closeConnection(conn);
        }
        return "getListEmployee()";
    }

    // NOT SAFE
    public String getListDepartment() throws SQLException {
        Connection conn = null;
        try {
            conn = ds.getConnection();
        } catch (Exception e) {
            System.err.println(e.getMessage());
        } finally {
            // the connection is not closed
        }
        return "getListEmployee()";
    }

    public void closeConnection(Connection conn) throws SQLException {
        if (conn != null)
            conn.close();
    }
}