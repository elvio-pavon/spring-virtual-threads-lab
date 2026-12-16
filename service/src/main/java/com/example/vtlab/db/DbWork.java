package com.example.vtlab.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import javax.sql.DataSource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.stereotype.Component;

/**
 * Holds one pool connection for a real read plus {@code pg_sleep}.
 * The sleep is what keeps the Hikari slot busy.
 */
@Component
public class DbWork {

    private final DataSource dataSource;

    public DbWork(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public String readProbe(int delayMs) {
        double seconds = delayMs / 1000.0;
        try (Connection connection = dataSource.getConnection();
                PreparedStatement select = connection.prepareStatement("SELECT note FROM probe WHERE id = 1");
                PreparedStatement sleep = connection.prepareStatement("SELECT pg_sleep(?)")) {
            String note;
            try (ResultSet rows = select.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("probe row id=1 is missing; check the Flyway migration");
                }
                note = rows.getString(1);
            }
            sleep.setDouble(1, seconds);
            try (ResultSet ignored = sleep.executeQuery()) {
                ignored.next();
            }
            return note;
        } catch (SQLTransientConnectionException ex) {
            throw new CannotGetJdbcConnectionException("Hikari could not acquire a connection in time", ex);
        } catch (SQLException ex) {
            throw new DataRetrievalFailureException("Database work failed", ex);
        }
    }
}
