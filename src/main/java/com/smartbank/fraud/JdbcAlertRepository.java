package com.smartbank.fraud;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * JDBC-backed AlertRepository persisting fraud alerts and their review history in MySQL.
 */
public class JdbcAlertRepository implements AlertRepository {

    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection get() throws SQLException;
    }

    private static final String REASON_DELIMITER = "\n";
    private final ConnectionSupplier connectionSupplier;

    public JdbcAlertRepository(ConnectionSupplier connectionSupplier) {
        this.connectionSupplier = Objects.requireNonNull(connectionSupplier, "connectionSupplier");
    }

    @Override
    public synchronized void save(FraudAlert alert) {
        Objects.requireNonNull(alert, "alert");
        String upsertAlert = "INSERT INTO fraud_alerts "
                + "(alert_id, transaction_id, account_number, amount, transaction_time, reasons, risk_score, status, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE status = VALUES(status), reasons = VALUES(reasons), risk_score = VALUES(risk_score)";

        try (Connection conn = connectionSupplier.get()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(upsertAlert)) {
                    ps.setString(1, alert.getAlertId());
                    ps.setString(2, alert.getTransactionId());
                    ps.setString(3, alert.getAccountNumber());
                    ps.setBigDecimal(4, alert.getAmount());
                    ps.setTimestamp(5, Timestamp.valueOf(alert.getTransactionTime()));
                    ps.setString(6, String.join(REASON_DELIMITER, alert.getReasons()));
                    ps.setInt(7, alert.getRiskScore());
                    ps.setString(8, alert.getStatus().name());
                    ps.setTimestamp(9, Timestamp.valueOf(alert.getCreatedAt()));
                    ps.executeUpdate();
                }

                // Sync status history cleanly
                try (PreparedStatement del = conn.prepareStatement("DELETE FROM fraud_alert_history WHERE alert_id = ?")) {
                    del.setString(1, alert.getAlertId());
                    del.executeUpdate();
                }

                String insertHist = "INSERT INTO fraud_alert_history (alert_id, status, changed_at, changed_by, note) VALUES (?, ?, ?, ?, ?)";
                try (PreparedStatement ps = conn.prepareStatement(insertHist)) {
                    for (FraudAlert.StatusChange change : alert.getHistory()) {
                        ps.setString(1, alert.getAlertId());
                        ps.setString(2, change.getStatus().name());
                        ps.setTimestamp(3, Timestamp.valueOf(change.getChangedAt()));
                        ps.setString(4, change.getChangedBy());
                        ps.setString(5, change.getNote());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }

                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save fraud alert to MySQL: " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<FraudAlert> findById(String alertId) {
        return querySingle("SELECT * FROM fraud_alerts WHERE alert_id = ?", alertId);
    }

    @Override
    public Optional<FraudAlert> findByTransactionId(String transactionId) {
        return querySingle("SELECT * FROM fraud_alerts WHERE transaction_id = ?", transactionId);
    }

    @Override
    public List<FraudAlert> findAll() {
        return queryList("SELECT * FROM fraud_alerts ORDER BY created_at ASC, alert_id ASC", null);
    }

    @Override
    public List<FraudAlert> findByStatus(FraudAlert.Status status) {
        return queryList("SELECT * FROM fraud_alerts WHERE status = ? ORDER BY created_at ASC, alert_id ASC", status.name());
    }

    private Optional<FraudAlert> querySingle(String sql, String param) {
        List<FraudAlert> results = queryList(sql, param);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    private List<FraudAlert> queryList(String sql, String param) {
        List<FraudAlert> alerts = new ArrayList<>();
        try (Connection conn = connectionSupplier.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            if (param != null) {
                ps.setString(1, param);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String alertId = rs.getString("alert_id");
                    String txId = rs.getString("transaction_id");
                    String accNum = rs.getString("account_number");
                    BigDecimal amount = rs.getBigDecimal("amount");
                    LocalDateTime txTime = rs.getTimestamp("transaction_time").toLocalDateTime();
                    String reasonsRaw = rs.getString("reasons");
                    List<String> reasons = reasonsRaw == null || reasonsRaw.isBlank()
                            ? List.of("Flagged by fraud rules")
                            : Arrays.asList(reasonsRaw.split(REASON_DELIMITER));
                    int riskScore = rs.getInt("risk_score");
                    FraudAlert.Status status = FraudAlert.Status.valueOf(rs.getString("status"));
                    LocalDateTime createdAt = rs.getTimestamp("created_at").toLocalDateTime();
                    List<FraudAlert.StatusChange> history = loadHistory(conn, alertId);

                    alerts.add(FraudAlert.rehydrate(
                            alertId, txId, accNum, amount, txTime, reasons, riskScore, createdAt, status, history));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load fraud alerts from MySQL: " + e.getMessage(), e);
        }
        return alerts;
    }

    private List<FraudAlert.StatusChange> loadHistory(Connection conn, String alertId) throws SQLException {
        List<FraudAlert.StatusChange> history = new ArrayList<>();
        String sql = "SELECT status, changed_at, changed_by, note FROM fraud_alert_history WHERE alert_id = ? ORDER BY history_id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, alertId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    history.add(new FraudAlert.StatusChange(
                            FraudAlert.Status.valueOf(rs.getString("status")),
                            rs.getTimestamp("changed_at").toLocalDateTime(),
                            rs.getString("changed_by"),
                            rs.getString("note")
                    ));
                }
            }
        }
        return history;
    }
}
