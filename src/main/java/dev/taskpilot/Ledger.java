package dev.taskpilot;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** 业务步骤只绑定一次工具和参数。连接地址由宿主提供，禁止从模型输入中取值。 */
public final class Ledger {
    public record Key(String tenant, String actor, String task, String step) {}
    public record Entry(String id, Key key, String tool, String payload, String state, String receipt) {}

    private static final String SCOPE = "tenant_id=? AND actor_id=? AND task_id=? AND step_id=?";
    private final String url;

    public Ledger(String jdbcUrl) {
        String normalized = Objects.requireNonNull(jdbcUrl).toLowerCase(Locale.ROOT);
        if (!normalized.startsWith("jdbc:h2:") || normalized.startsWith("jdbc:h2:tcp:")
                || normalized.startsWith("jdbc:h2:ssl:") || normalized.matches("jdbc:h2:mem:(;.*)?")) {
            throw new IllegalArgumentException("Expected a local H2 file or named memory database");
        }
        url = normalized.startsWith("jdbc:h2:mem:") && !normalized.contains(";db_close_delay=")
                ? jdbcUrl + ";DB_CLOSE_DELAY=-1" : jdbcUrl;
        try (var c = DriverManager.getConnection(url); var s = c.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS operation_ledger (
                      tenant_id VARCHAR NOT NULL, actor_id VARCHAR NOT NULL,
                      task_id VARCHAR NOT NULL, step_id VARCHAR NOT NULL,
                      operation_id VARCHAR(36) NOT NULL UNIQUE,
                      tool_name VARCHAR NOT NULL, payload VARCHAR NOT NULL,
                      phase VARCHAR(16) DEFAULT 'PENDING' NOT NULL
                        CHECK (phase IN ('PENDING','READY','IN_FLIGHT','UNKNOWN','DONE','CANCELLED')),
                      receipt VARCHAR,
                      CHECK ((phase='DONE') = (receipt IS NOT NULL)),
                      PRIMARY KEY (tenant_id, actor_id, task_id, step_id)
                    )""");
        } catch (SQLException e) {
            throw new IllegalStateException("Ledger initialization failed", e);
        }
    }

    private static void bind(PreparedStatement s, int first, Key key) throws SQLException {
        s.setString(first, key.tenant());
        s.setString(first + 1, key.actor());
        s.setString(first + 2, key.task());
        s.setString(first + 3, key.step());
    }

    private static Entry find(Connection c, Key key) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT operation_id, tool_name, payload, phase, receipt FROM operation_ledger WHERE " + SCOPE)) {
            bind(s, 1, key);
            try (var row = s.executeQuery()) {
                return row.next() ? new Entry(row.getString(1), key, row.getString(2), row.getString(3),
                        row.getString(4), row.getString(5)) : null;
            }
        }
    }

    public Entry get(Key key) {
        if (key == null) return null;
        try (var c = DriverManager.getConnection(url)) {
            return find(c, key);
        } catch (SQLException e) {
            throw new IllegalStateException("Ledger read failed", e);
        }
    }

    public Entry prepare(Key key, String tool, String payload) {
        Objects.requireNonNull(key);
        try (var c = DriverManager.getConnection(url)) {
            Entry saved = find(c, key);
            if (saved != null) return saved;
            String id = UUID.randomUUID().toString();
            try (var s = c.prepareStatement("""
                    INSERT INTO operation_ledger(tenant_id, actor_id, task_id, step_id,
                                                 operation_id, tool_name, payload)
                    VALUES (?,?,?,?,?,?,?)""")) {
                bind(s, 1, key);
                s.setString(5, id);
                s.setString(6, tool);
                s.setString(7, payload);
                s.executeUpdate();
                return new Entry(id, key, tool, payload, "PENDING", null);
            } catch (SQLException conflict) {
                // 另一个连接赢得同一业务键时，只读取其已提交的原始绑定，绝不覆盖。
                if (!"23505".equals(conflict.getSQLState())) throw conflict;
                Entry winner = find(c, key);
                if (winner == null) throw conflict;
                return winner;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Ledger preparation failed", e);
        }
    }

    public boolean approve(Key key, String id) {
        return change(key, id, "PENDING", null, "READY", null);
    }

    public boolean cancel(Key key, String id) {
        return change(key, id, "PENDING", "READY", "CANCELLED", null);
    }

    public boolean claim(Key key, String id) {
        return change(key, id, "READY", null, "IN_FLIGHT", null);
    }

    public boolean uncertain(Key key, String id) {
        return change(key, id, "IN_FLIGHT", null, "UNKNOWN", null);
    }

    public boolean complete(Key key, String id, String receipt) {
        if (receipt == null || receipt.isBlank()) return false;
        return change(key, id, "IN_FLIGHT", "UNKNOWN", "DONE", receipt);
    }

    // 一条自动提交的 UPDATE 同时检查身份、操作编号和前态，回执与终态不可分开提交。
    private boolean change(Key key, String id, String from, String alternate, String to, String receipt) {
        if (key == null || id == null) return false;
        String sql = "UPDATE operation_ledger SET phase=?, receipt=? WHERE " + SCOPE
                + " AND operation_id=? AND phase IN (?,?)";
        try (var c = DriverManager.getConnection(url); var s = c.prepareStatement(sql)) {
            s.setString(1, to);
            s.setString(2, receipt);
            bind(s, 3, key);
            s.setString(7, id);
            s.setString(8, from);
            s.setString(9, alternate);
            return s.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Ledger state transition failed", e);
        }
    }
}
