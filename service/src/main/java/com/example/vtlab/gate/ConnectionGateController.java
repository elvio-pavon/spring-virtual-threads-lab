package com.example.vtlab.gate;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(prefix = "lab.gate", name = "enabled", havingValue = "true")
public class ConnectionGateController {

    private final DataSource dataSource;
    private final ConnectionGate gate;

    public ConnectionGateController(DataSource dataSource, ConnectionGate gate) {
        this.dataSource = dataSource;
        this.gate = gate;
    }

    @PostMapping("/lab/internal/arm")
    void arm() {
        gate.arm();
    }

    @GetMapping("/lab/internal/holding")
    int holding() {
        return gate.holding();
    }

    @PostMapping("/lab/internal/hold-connection")
    void hold() throws SQLException, InterruptedException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
            gate.awaitRelease();
        } catch (SQLTransientConnectionException ex) {
            throw new CannotGetJdbcConnectionException("Hikari could not acquire a connection in time", ex);
        }
    }

    @PostMapping("/lab/internal/release-connections")
    void release() {
        gate.releaseAll();
    }
}
