import com.smartbank.fraud.FraudAlert;
import com.smartbank.fraud.FraudDetection;
import com.smartbank.fraud.FraudRules;
import com.smartbank.fraud.JdbcAlertRepository;
import com.smartbank.fraud.Transaction;
import com.smartbank.fraud.TransactionMonitor;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Core application service powering SmartBank's multi-account banking operations,
 * savings goals, beneficiaries, statement analytics, and persistent fraud detection.
 */
public class BankingService {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final SecureRandom random = new SecureRandom();
    private final FraudDetection fraudDetection;

    public BankingService() {
        this.fraudDetection = new FraudDetection(
                new FraudRules(),
                new TransactionMonitor(),
                new JdbcAlertRepository(DatabaseConnection::getConnection)
        );
        preloadFraudMonitorFromDb();
    }

    public FraudDetection getFraudDetection() {
        return fraudDetection;
    }

    // -----------------------------------------------------------------
    // Accounts Management
    // -----------------------------------------------------------------


    public List<Map<String, Object>> getUserAccounts(int userId, String primaryAccount) throws SQLException {
        if (userId <= 0) {
            throw new IllegalArgumentException("Valid user ID is required.");
        }

        ensurePrimaryAccountLinked(userId, primaryAccount);

        String sql = """
        SELECT a.account_number, a.account_holder_name, a.account_type,
               a.balance, a.interest_rate, a.status, a.created_at,
               a.operating_instruction
        FROM accounts a
        WHERE EXISTS (
               SELECT 1
               FROM account_holders ah
               WHERE ah.account_number = a.account_number
                 AND ah.user_id = ?
                 AND ah.holder_status = 'ACTIVE'
           )
        ORDER BY a.created_at ASC
        """;

        List<Map<String, Object>> list = new ArrayList<>();

        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {

            ps.setInt(1, userId);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapAccountRow(rs));
                }
            }
        }

        return list;
    }

    public Map<String, Object> openAccount(User user, String accountType, double initialDeposit) throws SQLException {
        String cleanType = normalizeAccountType(accountType);
        if (initialDeposit < 0 || !Double.isFinite(initialDeposit)) {
            throw new IllegalArgumentException("Initial deposit cannot be negative.");
        }
        double interestRate = switch (cleanType) {
            case "Savings" -> 3.50;
            case "Checking" -> 0.50;
            case "Fixed Deposit" -> 6.80;
            default -> 2.50;
        };

        String accNumber = generateUniqueAccountNumber();
        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                String insertAcc = "INSERT INTO accounts (account_number, account_holder_name, user_id, account_type, balance, interest_rate, status) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE')";
                try (PreparedStatement ps = conn.prepareStatement(insertAcc)) {
                    ps.setString(1, accNumber);
                    ps.setString(2, user.getFullName());
                    ps.setInt(3, user.getUserId());
                    ps.setString(4, cleanType);
                    ps.setDouble(5, roundMoney(initialDeposit));
                    ps.setDouble(6, interestRate);
                    ps.executeUpdate();
                }


                String insertHolder = """
    INSERT INTO account_holders
        (account_number, user_id, holder_role, holder_status)
    VALUES (?, ?, 'PRIMARY', 'ACTIVE')
    """;

                try (PreparedStatement ps = conn.prepareStatement(insertHolder)) {
                    ps.setString(1, accNumber);
                    ps.setInt(2, user.getUserId());
                    ps.executeUpdate();
                }


                if (initialDeposit > 0) {
                    String txnId = newTxnId("DEP");
                    Timestamp now = Timestamp.valueOf(LocalDateTime.now());
                    insertTransaction(conn, txnId, accNumber, "DEPOSIT", roundMoney(initialDeposit),
                            now, "SUCCESS", null, "Opening deposit for " + cleanType + " account");
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }

        if (initialDeposit > 0) {
            analyzeSafely(Transaction.deposit(newTxnId("FDEP"), accNumber, roundMoney(initialDeposit), LocalDateTime.now()));
        }
        return getOwnedAccount(user, accNumber);
    }

    public Map<String, Object> updateAccountStatus(User user, String accountNumber, String newStatus) throws SQLException {
        String cleanStatus = newStatus == null ? "" : newStatus.trim().toUpperCase(Locale.ROOT);
        if (!cleanStatus.equals("ACTIVE") && !cleanStatus.equals("FROZEN")) {
            throw new IllegalArgumentException("Status must be ACTIVE or FROZEN.");
        }
        getOwnedAccount(user, accountNumber); // verifies ownership
        String sql = "UPDATE accounts SET status = ? WHERE account_number = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, cleanStatus);
            ps.setString(2, accountNumber.trim());
            ps.executeUpdate();
        }
        return getOwnedAccount(user, accountNumber);
    }

    public Map<String, Object> lookupAccount(String accountNumber) throws SQLException {
        if (accountNumber == null || accountNumber.isBlank()) {
            throw new IllegalArgumentException("Account number is required.");
        }
        String sql = "SELECT account_number, account_holder_name, account_type, status FROM accounts WHERE account_number = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountNumber.trim());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("accountNumber", rs.getString("account_number"));
                info.put("accountHolderName", rs.getString("account_holder_name"));
                info.put("accountType", rs.getString("account_type"));
                info.put("status", rs.getString("status"));
                return info;
            }
        }
    }

    // -----------------------------------------------------------------
    // Core Money Operations
    // -----------------------------------------------------------------

    public Map<String, Object> deposit(User user, String accountNumber, double amount, String note) throws SQLException {
        double cleanAmount = validatePositiveAmount(amount);
        String accNum = resolveOwnedAccountNumber(user, accountNumber);
        String txnId = newTxnId("DEP");
        LocalDateTime now = LocalDateTime.now();
        double oldBalance;
        double newBalance;

        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                AccountRow acc = lockAccount(conn, accNum);
                assertDirectOperationAllowed(conn, user.getUserId(), accNum);
                if (!"ACTIVE".equalsIgnoreCase(acc.status)) {
                    throw new IllegalStateException("Account " + accNum + " is " + acc.status + " and cannot accept deposits.");
                }
                oldBalance = acc.balance;
                newBalance = roundMoney(oldBalance + cleanAmount);

                try (PreparedStatement ps = conn.prepareStatement("UPDATE accounts SET balance = ? WHERE account_number = ?")) {
                    ps.setDouble(1, newBalance);
                    ps.setString(2, accNum);
                    ps.executeUpdate();
                }

                String desc = (note != null && !note.isBlank()) ? note.trim() : "Online Deposit to Account " + accNum;
                insertTransaction(conn, txnId, accNum, "DEPOSIT", cleanAmount, Timestamp.valueOf(now), "SUCCESS", null, desc);
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }

        Optional<FraudAlert> alert = analyzeSafely(Transaction.deposit(txnId, accNum, cleanAmount, now));
        return buildTxnResult(txnId, "DEPOSIT", accNum, null, cleanAmount, oldBalance, newBalance, now, alert.orElse(null));
    }

    public Map<String, Object> withdraw(User user, String accountNumber, double amount, String note) throws SQLException {
        double cleanAmount = validatePositiveAmount(amount);
        String accNum = resolveOwnedAccountNumber(user, accountNumber);
        String txnId = newTxnId("WTH");
        LocalDateTime now = LocalDateTime.now();
        double oldBalance;
        double newBalance;

        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                AccountRow acc = lockAccount(conn, accNum);
                assertDirectOperationAllowed(conn, user.getUserId(), accNum);
                if (!"ACTIVE".equalsIgnoreCase(acc.status)) {
                    throw new IllegalStateException("Account " + accNum + " is " + acc.status + " and cannot process withdrawals.");
                }
                if (acc.balance < cleanAmount) {
                    insertTransaction(conn, newTxnId("FAIL-WTH"), accNum, "WITHDRAWAL", cleanAmount,
                            Timestamp.valueOf(now), "FAILED", null, "Declined: Insufficient balance");
                    conn.commit();
                    throw new IllegalArgumentException(String.format(Locale.ROOT,
                            "Insufficient balance. Available: %.2f, Requested: %.2f", acc.balance, cleanAmount));
                }
                oldBalance = acc.balance;
                newBalance = roundMoney(oldBalance - cleanAmount);

                try (PreparedStatement ps = conn.prepareStatement("UPDATE accounts SET balance = ? WHERE account_number = ?")) {
                    ps.setDouble(1, newBalance);
                    ps.setString(2, accNum);
                    ps.executeUpdate();
                }

                String desc = (note != null && !note.isBlank()) ? note.trim() : "Online Withdrawal from Account " + accNum;
                insertTransaction(conn, txnId, accNum, "WITHDRAWAL", cleanAmount, Timestamp.valueOf(now), "SUCCESS", null, desc);
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }

        Optional<FraudAlert> alert = analyzeSafely(Transaction.withdrawal(txnId, accNum, cleanAmount, now));
        return buildTxnResult(txnId, "WITHDRAWAL", accNum, null, cleanAmount, oldBalance, newBalance, now, alert.orElse(null));
    }

    public Map<String, Object> transfer(User user, String fromAccount, String toAccount, double amount, String note) throws SQLException {
        double cleanAmount = validatePositiveAmount(amount);
        String senderAcc = resolveOwnedAccountNumber(user, fromAccount);
        if (toAccount == null || toAccount.isBlank()) {
            throw new IllegalArgumentException("Recipient account number is required.");
        }
        String recipientAcc = toAccount.trim();
        if (senderAcc.equalsIgnoreCase(recipientAcc)) {
            throw new IllegalArgumentException("Sender and recipient account numbers cannot be the same.");
        }

        String commonTxnId = newTxnId("TRF");
        LocalDateTime now = LocalDateTime.now();
        double senderOldBalance;
        double senderNewBalance;

        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // Consistent lock order prevents deadlocks
                AccountRow sender;
                AccountRow recipient;
                if (senderAcc.compareTo(recipientAcc) <= 0) {
                    sender = lockAccount(conn, senderAcc);
                    recipient = lockAccount(conn, recipientAcc);
                } else {
                    recipient = lockAccount(conn, recipientAcc);
                    sender = lockAccount(conn, senderAcc);
                }
                assertDirectOperationAllowed(conn, user.getUserId(), senderAcc);

                if (!"ACTIVE".equalsIgnoreCase(sender.status)) {
                    throw new IllegalStateException("Sender account " + senderAcc + " is " + sender.status + ".");
                }
                if (!"ACTIVE".equalsIgnoreCase(recipient.status)) {
                    throw new IllegalStateException("Recipient account " + recipientAcc + " is " + recipient.status + ".");
                }
                if (sender.balance < cleanAmount) {
                    insertTransaction(conn, newTxnId("FAIL-TRF"), senderAcc, "TRANSFER_DEBIT", cleanAmount,
                            Timestamp.valueOf(now), "FAILED", recipientAcc, "Declined: Insufficient balance for transfer");
                    conn.commit();
                    throw new IllegalArgumentException(String.format(Locale.ROOT,
                            "Insufficient balance. Available: %.2f, Transfer amount: %.2f", sender.balance, cleanAmount));
                }

                senderOldBalance = sender.balance;
                senderNewBalance = roundMoney(senderOldBalance - cleanAmount);

                try (PreparedStatement debit = conn.prepareStatement("UPDATE accounts SET balance = balance - ? WHERE account_number = ?")) {
                    debit.setDouble(1, cleanAmount);
                    debit.setString(2, senderAcc);
                    debit.executeUpdate();
                }
                try (PreparedStatement credit = conn.prepareStatement("UPDATE accounts SET balance = balance + ? WHERE account_number = ?")) {
                    credit.setDouble(1, cleanAmount);
                    credit.setString(2, recipientAcc);
                    credit.executeUpdate();
                }

                String suffix = (note != null && !note.isBlank()) ? " — " + note.trim() : "";
                insertTransaction(conn, commonTxnId + "-OUT", senderAcc, "TRANSFER_DEBIT", cleanAmount,
                        Timestamp.valueOf(now), "SUCCESS", recipientAcc,
                        "Transfer to " + recipientAcc + " (" + recipient.holderName + ")" + suffix);
                insertTransaction(conn, commonTxnId + "-IN", recipientAcc, "TRANSFER_CREDIT", cleanAmount,
                        Timestamp.valueOf(now), "SUCCESS", senderAcc,
                        "Transfer from " + senderAcc + " (" + sender.holderName + ")" + suffix);

                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }

        Optional<FraudAlert> alert = analyzeSafely(Transaction.transfer(commonTxnId, senderAcc, recipientAcc, cleanAmount, now));
        return buildTxnResult(commonTxnId, "TRANSFER", senderAcc, recipientAcc, cleanAmount, senderOldBalance, senderNewBalance, now, alert.orElse(null));
    }

    // -----------------------------------------------------------------
    // Transactions, Analytics & CSV Export
    // -----------------------------------------------------------------

    public List<Map<String, Object>> getTransactions(User user, String accountNumber, String typeFilter,
                                                     String statusFilter, String search, int limit) throws SQLException {
        List<String> ownedNumbers = getOwnedAccountNumbers(user);
        if (ownedNumbers.isEmpty()) return List.of();

        StringBuilder sql = new StringBuilder(
                "SELECT transaction_id, account_number, transaction_type, amount, date_time, status, reference_account, description "
                        + "FROM transactions WHERE ");
        List<Object> params = new ArrayList<>();

        if (accountNumber != null && !accountNumber.isBlank() && !"ALL".equalsIgnoreCase(accountNumber.trim())) {
            String acc = resolveOwnedAccountNumber(user, accountNumber);
            sql.append("account_number = ?");
            params.add(acc);
        } else {
            sql.append("account_number IN (");
            for (int i = 0; i < ownedNumbers.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                params.add(ownedNumbers.get(i));
            }
            sql.append(')');
        }

        if (typeFilter != null && !typeFilter.isBlank() && !"ALL".equalsIgnoreCase(typeFilter.trim())) {
            sql.append(" AND transaction_type = ?");
            params.add(typeFilter.trim().toUpperCase(Locale.ROOT));
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"ALL".equalsIgnoreCase(statusFilter.trim())) {
            sql.append(" AND status = ?");
            params.add(statusFilter.trim().toUpperCase(Locale.ROOT));
        }
        if (search != null && !search.isBlank()) {
            String like = "%" + search.trim().toLowerCase(Locale.ROOT) + "%";
            sql.append(" AND (LOWER(transaction_id) LIKE ? OR LOWER(COALESCE(description,'')) LIKE ? OR LOWER(COALESCE(reference_account,'')) LIKE ?)");
            params.add(like);
            params.add(like);
            params.add(like);
        }

        sql.append(" ORDER BY date_time DESC LIMIT ?");
        params.add(Math.max(1, Math.min(limit <= 0 ? 100 : limit, 500)));

        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapTransactionRow(rs));
                }
            }
        }
        return rows;
    }

    public Map<String, Object> getAnalytics(User user, String accountNumber) throws SQLException {
        List<Map<String, Object>> accounts = getUserAccounts(user.getUserId(), user.getAccountNumber());
        double totalBalance = 0;
        for (Map<String, Object> a : accounts) {
            totalBalance += ((Number) a.get("balance")).doubleValue();
        }

        List<Map<String, Object>> txns = getTransactions(user, accountNumber, null, null, null, 500);
        double totalCredited = 0;
        double totalDebited = 0;
        int successCount = 0;
        int failedCount = 0;

        // 7-day daily cashflow buckets
        LocalDate today = LocalDate.now();
        Map<LocalDate, double[]> daily = new LinkedHashMap<>();
        for (int i = 6; i >= 0; i--) {
            daily.put(today.minusDays(i), new double[]{0.0, 0.0});
        }

        for (Map<String, Object> t : txns) {
            String status = (String) t.get("status");
            String type = (String) t.get("transactionType");
            double amt = ((Number) t.get("amount")).doubleValue();
            if ("FAILED".equalsIgnoreCase(status)) {
                failedCount++;
                continue;
            }
            successCount++;
            boolean isDebit = isDebitType(type);
            if (isDebit) totalDebited += amt;
            else totalCredited += amt;

            String dtStr = (String) t.get("dateTime");
            if (dtStr != null && dtStr.length() >= 10) {
                LocalDate d = LocalDate.parse(dtStr.substring(0, 10));
                double[] bucket = daily.get(d);
                if (bucket != null) {
                    if (isDebit) bucket[1] += amt;
                    else bucket[0] += amt;
                }
            }
        }

        List<Map<String, Object>> dailyFlow = new ArrayList<>();
        for (Map.Entry<LocalDate, double[]> e : daily.entrySet()) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("date", e.getKey().toString());
            point.put("label", e.getKey().getMonth().name().substring(0, 3) + " " + e.getKey().getDayOfMonth());
            point.put("credits", roundMoney(e.getValue()[0]));
            point.put("debits", roundMoney(e.getValue()[1]));
            dailyFlow.add(point);
        }

        List<String> owned = getOwnedAccountNumbers(user);
        int openAlerts = 0;
        for (FraudAlert alert : fraudDetection.getFlaggedAlerts()) {
            if ("ADMIN".equalsIgnoreCase(user.getRole()) || owned.contains(alert.getAccountNumber())) {
                openAlerts++;
            }
        }

        List<Map<String, Object>> goals = listGoals(user.getUserId());
        double totalSavedInGoals = 0;
        for (Map<String, Object> g : goals) {
            totalSavedInGoals += ((Number) g.get("currentAmount")).doubleValue();
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalBalance", roundMoney(totalBalance));
        summary.put("totalSavedInGoals", roundMoney(totalSavedInGoals));
        summary.put("totalCredited", roundMoney(totalCredited));
        summary.put("totalDebited", roundMoney(totalDebited));
        summary.put("netCashflow", roundMoney(totalCredited - totalDebited));
        summary.put("transactionCount", txns.size());
        summary.put("successCount", successCount);
        summary.put("failedCount", failedCount);
        summary.put("openFraudAlerts", openAlerts);
        summary.put("accountCount", accounts.size());
        summary.put("goalCount", goals.size());
        summary.put("dailyFlow", dailyFlow);
        return summary;
    }

    public String exportTransactionsCsv(User user, String accountNumber) throws SQLException {
        List<Map<String, Object>> txns = getTransactions(user, accountNumber, null, null, null, 500);
        StringBuilder sb = new StringBuilder();
        sb.append("Transaction ID,Account Number,Type,Amount,Date Time,Status,Reference Account,Description\n");
        for (Map<String, Object> t : txns) {
            sb.append(csvCell(t.get("transactionId"))).append(',')
              .append(csvCell(t.get("accountNumber"))).append(',')
              .append(csvCell(t.get("transactionType"))).append(',')
              .append(t.get("amount")).append(',')
              .append(csvCell(t.get("dateTime"))).append(',')
              .append(csvCell(t.get("status"))).append(',')
              .append(csvCell(t.get("referenceAccount"))).append(',')
              .append(csvCell(t.get("description"))).append('\n');
        }
        return sb.toString();
    }

    // -----------------------------------------------------------------
    // Beneficiaries (Saved Payees)
    // -----------------------------------------------------------------

    public List<Map<String, Object>> listBeneficiaries(int userId) throws SQLException {
        String sql = "SELECT b.beneficiary_id, b.nickname, b.account_number, b.bank_name, b.created_at, a.account_holder_name "
                + "FROM beneficiaries b LEFT JOIN accounts a ON b.account_number = a.account_number "
                + "WHERE b.user_id = ? ORDER BY b.created_at DESC";
        List<Map<String, Object>> list = new ArrayList<>();
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("beneficiaryId", rs.getInt("beneficiary_id"));
                    m.put("nickname", rs.getString("nickname"));
                    m.put("accountNumber", rs.getString("account_number"));
                    m.put("bankName", rs.getString("bank_name"));
                    m.put("accountHolderName", rs.getString("account_holder_name"));
                    Timestamp ts = rs.getTimestamp("created_at");
                    m.put("createdAt", ts != null ? ts.toLocalDateTime().format(TS_FMT) : "");
                    list.add(m);
                }
            }
        }
        return list;
    }

    public Map<String, Object> addBeneficiary(User user, String nickname, String accountNumber, String bankName) throws SQLException {
        if (nickname == null || nickname.isBlank()) throw new IllegalArgumentException("Nickname is required.");
        if (accountNumber == null || accountNumber.isBlank()) throw new IllegalArgumentException("Account number is required.");
        String accNum = accountNumber.trim();
        Map<String, Object> target = lookupAccount(accNum);
        if (target == null) {
            throw new IllegalArgumentException("Account '" + accNum + "' was not found in SmartBank.");
        }
        if (getOwnedAccountNumbers(user).contains(accNum)) {
            throw new IllegalArgumentException("You don't need to save your own account as a beneficiary.");
        }
        String bank = (bankName == null || bankName.isBlank()) ? "SmartBank" : bankName.trim();

        String sql = "INSERT INTO beneficiaries (user_id, nickname, account_number, bank_name) VALUES (?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE nickname = VALUES(nickname), bank_name = VALUES(bank_name)";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, user.getUserId());
            ps.setString(2, nickname.trim());
            ps.setString(3, accNum);
            ps.setString(4, bank);
            ps.executeUpdate();
        }
        return listBeneficiaries(user.getUserId()).stream()
                .filter(b -> accNum.equals(b.get("accountNumber")))
                .findFirst().orElse(Map.of());
    }

    public void deleteBeneficiary(int userId, int beneficiaryId) throws SQLException {
        String sql = "DELETE FROM beneficiaries WHERE beneficiary_id = ? AND user_id = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, beneficiaryId);
            ps.setInt(2, userId);
            if (ps.executeUpdate() == 0) {
                throw new IllegalArgumentException("Beneficiary not found.");
            }
        }
    }

    // -----------------------------------------------------------------
    // Savings Goals / Pots
    // -----------------------------------------------------------------

    public List<Map<String, Object>> listGoals(int userId) throws SQLException {
        String sql = "SELECT goal_id, account_number, title, target_amount, current_amount, status, created_at "
                + "FROM savings_goals WHERE user_id = ? ORDER BY created_at DESC";
        List<Map<String, Object>> list = new ArrayList<>();
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapGoalRow(rs));
                }
            }
        }
        return list;
    }

    public Map<String, Object> createGoal(User user, String accountNumber, String title, double targetAmount) throws SQLException {
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Goal title is required.");
        double target = validatePositiveAmount(targetAmount);
        String accNum = resolveOwnedAccountNumber(user, accountNumber);

        int goalId = 0;
        String sql = "INSERT INTO savings_goals (user_id, account_number, title, target_amount, current_amount, status) VALUES (?, ?, ?, ?, 0.00, 'ACTIVE')";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setInt(1, user.getUserId());
            ps.setString(2, accNum);
            ps.setString(3, title.trim());
            ps.setDouble(4, target);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) goalId = keys.getInt(1);
            }
        }
        return getGoal(user.getUserId(), goalId);
    }

    public Map<String, Object> contributeGoal(User user, int goalId, double amount) throws SQLException {
        double cleanAmount = validatePositiveAmount(amount);
        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                GoalRow goal = lockGoal(conn, user.getUserId(), goalId);
                AccountRow acc = lockAccount(conn, goal.accountNumber);
                assertDirectOperationAllowed(conn, user.getUserId(), goal.accountNumber);
                if (!"ACTIVE".equalsIgnoreCase(acc.status)) {
                    throw new IllegalStateException("Linked account " + goal.accountNumber + " is " + acc.status + ".");
                }
                if (acc.balance < cleanAmount) {
                    throw new IllegalArgumentException("Insufficient balance in account " + goal.accountNumber + ".");
                }
                double newGoalAmount = roundMoney(goal.currentAmount + cleanAmount);
                String newStatus = newGoalAmount >= goal.targetAmount ? "COMPLETED" : "ACTIVE";

                try (PreparedStatement ps = conn.prepareStatement("UPDATE accounts SET balance = balance - ? WHERE account_number = ?")) {
                    ps.setDouble(1, cleanAmount);
                    ps.setString(2, goal.accountNumber);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement("UPDATE savings_goals SET current_amount = ?, status = ? WHERE goal_id = ?")) {
                    ps.setDouble(1, newGoalAmount);
                    ps.setString(2, newStatus);
                    ps.setInt(3, goalId);
                    ps.executeUpdate();
                }
                insertTransaction(conn, newTxnId("GOAL"), goal.accountNumber, "GOAL_CONTRIBUTION", cleanAmount,
                        Timestamp.valueOf(LocalDateTime.now()), "SUCCESS", null, "Saved to goal: " + goal.title);
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
        return getGoal(user.getUserId(), goalId);
    }

    public Map<String, Object> withdrawGoal(User user, int goalId, double amount) throws SQLException {
        double cleanAmount = validatePositiveAmount(amount);
        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                GoalRow goal = lockGoal(conn, user.getUserId(), goalId);
                lockAccount(conn, goal.accountNumber);
                assertDirectOperationAllowed(conn, user.getUserId(), goal.accountNumber);
                if (goal.currentAmount < cleanAmount) {
                    throw new IllegalArgumentException("Goal balance is insufficient for that withdrawal.");
                }
                double newGoalAmount = roundMoney(goal.currentAmount - cleanAmount);
                String newStatus = newGoalAmount >= goal.targetAmount ? "COMPLETED" : "ACTIVE";

                try (PreparedStatement ps = conn.prepareStatement("UPDATE accounts SET balance = balance + ? WHERE account_number = ?")) {
                    ps.setDouble(1, cleanAmount);
                    ps.setString(2, goal.accountNumber);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement("UPDATE savings_goals SET current_amount = ?, status = ? WHERE goal_id = ?")) {
                    ps.setDouble(1, newGoalAmount);
                    ps.setString(2, newStatus);
                    ps.setInt(3, goalId);
                    ps.executeUpdate();
                }
                insertTransaction(conn, newTxnId("GWTH"), goal.accountNumber, "GOAL_WITHDRAWAL", cleanAmount,
                        Timestamp.valueOf(LocalDateTime.now()), "SUCCESS", null, "Reclaimed from goal: " + goal.title);
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
        return getGoal(user.getUserId(), goalId);
    }

    public void deleteGoal(User user, int goalId) throws SQLException {
        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                GoalRow goal = lockGoal(conn, user.getUserId(), goalId);
                lockAccount(conn, goal.accountNumber);
                assertDirectOperationAllowed(conn, user.getUserId(), goal.accountNumber);
                if (goal.currentAmount > 0) {
                    try (PreparedStatement ps = conn.prepareStatement("UPDATE accounts SET balance = balance + ? WHERE account_number = ?")) {
                        ps.setDouble(1, goal.currentAmount);
                        ps.setString(2, goal.accountNumber);
                        ps.executeUpdate();
                    }
                    insertTransaction(conn, newTxnId("GWTH"), goal.accountNumber, "GOAL_WITHDRAWAL", goal.currentAmount,
                            Timestamp.valueOf(LocalDateTime.now()), "SUCCESS", null, "Goal closed & refunded: " + goal.title);
                }
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM savings_goals WHERE goal_id = ? AND user_id = ?")) {
                    ps.setInt(1, goalId);
                    ps.setInt(2, user.getUserId());
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    // -----------------------------------------------------------------
    // Fraud Detection & Security Center
    // -----------------------------------------------------------------

    public Map<String, Object> getFraudOverview(User user) throws SQLException {
        List<String> owned = getOwnedAccountNumbers(user);
        boolean isAdmin = "ADMIN".equalsIgnoreCase(user.getRole());

        List<FraudAlert> allAlerts = fraudDetection.getAllAlerts();
        List<FraudAlert> visibleAlerts = new ArrayList<>();
        for (FraudAlert a : allAlerts) {
            if (isAdmin || owned.contains(a.getAccountNumber()) || a.getTransactionId().startsWith("SIM-")) {
                visibleAlerts.add(a);
            }
        }

        Map<FraudAlert.Status, Integer> byStatus = new EnumMap<>(FraudAlert.Status.class);
        Map<FraudAlert.RiskLevel, Integer> byRisk = new EnumMap<>(FraudAlert.RiskLevel.class);
        BigDecimal amountUnderAlert = BigDecimal.ZERO;
        List<Map<String, Object>> alertDtos = new ArrayList<>();

        // Newest / highest risk first
        List<FraudAlert> ordered = new ArrayList<>(visibleAlerts);
        ordered.sort((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()));

        for (FraudAlert a : ordered) {
            byStatus.merge(a.getStatus(), 1, Integer::sum);
            byRisk.merge(a.getRiskLevel(), 1, Integer::sum);
            amountUnderAlert = amountUnderAlert.add(a.getAmount());
            alertDtos.add(mapFraudAlert(a));
        }

        FraudRules rules = fraudDetection.getRules();
        Map<String, Object> ruleConfig = new LinkedHashMap<>();
        ruleConfig.put("highValueLimit", rules.getHighValueLimit());
        ruleConfig.put("maxTransactionsInWindow", rules.getMaxTransactionsInWindow());
        ruleConfig.put("frequencyWindowMinutes", rules.getFrequencyWindow().toMinutes());
        ruleConfig.put("maxSameAmountInWindow", rules.getMaxSameAmountInWindow());
        ruleConfig.put("repeatWindowMinutes", rules.getRepeatWindow().toMinutes());
        ruleConfig.put("maxTransfersInWindow", rules.getMaxTransfersInWindow());
        ruleConfig.put("transferWindowHours", Math.max(1, rules.getTransferWindow().toHours()));
        ruleConfig.put("unusualAmountMultiplier", rules.getUnusualAmountMultiplier());
        ruleConfig.put("minHistoryForPatternCheck", rules.getMinHistoryForPatternCheck());

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("monitoredTransactions", fraudDetection.getAnalysedTransactions().size());
        summary.put("totalAlerts", visibleAlerts.size());
        summary.put("flaggedCount", byStatus.getOrDefault(FraudAlert.Status.FLAGGED, 0));
        summary.put("reviewedCount", byStatus.getOrDefault(FraudAlert.Status.REVIEWED, 0));
        summary.put("confirmedCount", byStatus.getOrDefault(FraudAlert.Status.CONFIRMED_FRAUD, 0));
        summary.put("highRiskCount", byRisk.getOrDefault(FraudAlert.RiskLevel.HIGH, 0));
        summary.put("mediumRiskCount", byRisk.getOrDefault(FraudAlert.RiskLevel.MEDIUM, 0));
        summary.put("lowRiskCount", byRisk.getOrDefault(FraudAlert.RiskLevel.LOW, 0));
        summary.put("amountUnderAlert", amountUnderAlert);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", summary);
        out.put("alerts", alertDtos);
        out.put("rulesDescription", rules.describe());
        out.put("ruleConfig", ruleConfig);
        return out;
    }

    public Map<String, Object> reviewAlert(User user, String alertId, String action, String note, boolean freezeAccount) throws SQLException {
        if (alertId == null || alertId.isBlank()) throw new IllegalArgumentException("Alert ID is required.");
        String reviewer = user.getFullName() + " (" + user.getUsername() + ")";
        FraudAlert updated;
        if ("CONFIRM_FRAUD".equalsIgnoreCase(action) || "CONFIRM".equalsIgnoreCase(action)) {
            updated = fraudDetection.confirmFraud(alertId.trim(), reviewer, note);
            if (freezeAccount) {
                try (Connection conn = DatabaseConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement("UPDATE accounts SET status = 'FROZEN' WHERE account_number = ?")) {
                    ps.setString(1, updated.getAccountNumber());
                    ps.executeUpdate();
                }
            }
        } else if ("MARK_REVIEWED".equalsIgnoreCase(action) || "REVIEW".equalsIgnoreCase(action)) {
            updated = fraudDetection.markReviewed(alertId.trim(), reviewer, note);
        } else {
            throw new IllegalArgumentException("Unsupported action. Use MARK_REVIEWED or CONFIRM_FRAUD.");
        }
        return mapFraudAlert(updated);
    }

    public Map<String, Object> updateFraudRules(Map<String, Object> body) {
        FraudRules rules = fraudDetection.getRules();
        double highValue = JsonUtil.num(body, "highValueLimit", rules.getHighValueLimit().doubleValue());
        int maxTx = JsonUtil.integer(body, "maxTransactionsInWindow", rules.getMaxTransactionsInWindow());
        int freqMin = JsonUtil.integer(body, "frequencyWindowMinutes", (int) rules.getFrequencyWindow().toMinutes());
        int maxRepeat = JsonUtil.integer(body, "maxSameAmountInWindow", rules.getMaxSameAmountInWindow());
        int repeatMin = JsonUtil.integer(body, "repeatWindowMinutes", (int) rules.getRepeatWindow().toMinutes());
        int maxTransfers = JsonUtil.integer(body, "maxTransfersInWindow", rules.getMaxTransfersInWindow());
        int transferHours = JsonUtil.integer(body, "transferWindowHours", (int) Math.max(1, rules.getTransferWindow().toHours()));
        double unusualMult = JsonUtil.num(body, "unusualAmountMultiplier", rules.getUnusualAmountMultiplier());
        int minHistory = JsonUtil.integer(body, "minHistoryForPatternCheck", rules.getMinHistoryForPatternCheck());

        rules.setHighValueLimit(highValue)
             .setFrequencyRule(maxTx, Duration.ofMinutes(Math.max(1, freqMin)))
             .setRepeatRule(maxRepeat, Duration.ofMinutes(Math.max(1, repeatMin)))
             .setTransferRule(maxTransfers, Duration.ofHours(Math.max(1, transferHours)))
             .setUnusualAmountRule(unusualMult, minHistory);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rulesDescription", rules.describe());
        res.put("message", "Fraud detection thresholds updated.");
        return res;
    }

    public Map<String, Object> simulateFraud(User user, String accountNumber, String typeStr, String targetAccount, double amount, int repeatCount) {
        double cleanAmount = validatePositiveAmount(amount);
        int count = Math.max(1, Math.min(repeatCount, 15));
        String acc = (accountNumber == null || accountNumber.isBlank()) ? user.getAccountNumber() : accountNumber.trim();
        Transaction.Type type = switch ((typeStr == null ? "DEPOSIT" : typeStr.trim().toUpperCase(Locale.ROOT))) {
            case "WITHDRAWAL" -> Transaction.Type.WITHDRAWAL;
            case "TRANSFER" -> Transaction.Type.TRANSFER;
            default -> Transaction.Type.DEPOSIT;
        };
        String target = (type == Transaction.Type.TRANSFER)
                ? ((targetAccount == null || targetAccount.isBlank() || targetAccount.trim().equals(acc)) ? "SIM-EXT-9999" : targetAccount.trim())
                : null;

        List<Map<String, Object>> results = new ArrayList<>();
        int triggered = 0;
        LocalDateTime base = LocalDateTime.now();
        for (int i = 0; i < count; i++) {
            String simId = "SIM-" + System.currentTimeMillis() + "-" + i + "-" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
            Transaction tx = new Transaction(simId, acc, target, BigDecimal.valueOf(cleanAmount), type, base.plusSeconds(i));
            Optional<FraudAlert> alert = fraudDetection.analyze(tx);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("transactionId", simId);
            row.put("accountNumber", acc);
            row.put("type", type.getLabel());
            row.put("amount", cleanAmount);
            row.put("flagged", alert.isPresent());
            if (alert.isPresent()) {
                triggered++;
                row.put("alert", mapFraudAlert(alert.get()));
            }
            results.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("simulatedCount", count);
        out.put("alertsTriggered", triggered);
        out.put("results", results);
        return out;
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private void preloadFraudMonitorFromDb() {
        String sql = "SELECT transaction_id, account_number, transaction_type, amount, date_time, reference_account "
                + "FROM transactions WHERE status = 'SUCCESS' ORDER BY date_time ASC LIMIT 500";
        List<Transaction> history = new ArrayList<>();
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String txId = rs.getString("transaction_id");
                String acc = rs.getString("account_number");
                String type = rs.getString("transaction_type");
                BigDecimal amount = rs.getBigDecimal("amount");
                Timestamp ts = rs.getTimestamp("date_time");
                String ref = rs.getString("reference_account");
                if (amount == null || amount.signum() <= 0 || ts == null) continue;

                LocalDateTime dt = ts.toLocalDateTime();
                if ("DEPOSIT".equalsIgnoreCase(type)) {
                    history.add(new Transaction(txId, acc, null, amount, Transaction.Type.DEPOSIT, dt));
                } else if ("WITHDRAWAL".equalsIgnoreCase(type)) {
                    history.add(new Transaction(txId, acc, null, amount, Transaction.Type.WITHDRAWAL, dt));
                } else if ("TRANSFER_DEBIT".equalsIgnoreCase(type) && ref != null && !ref.isBlank() && !ref.equals(acc)) {
                    history.add(new Transaction(txId, acc, ref, amount, Transaction.Type.TRANSFER, dt));
                }
            }
            fraudDetection.preloadHistory(history);
        } catch (Exception e) {
            System.err.println("[WARN] Could not preload fraud transaction history: " + e.getMessage());
        }
    }

    private Optional<FraudAlert> analyzeSafely(Transaction tx) {
        try {
            return fraudDetection.analyze(tx);
        } catch (Exception e) {
            System.err.println("[WARN] Fraud analysis skipped for " + tx.getTransactionId() + ": " + e.getMessage());
            return Optional.empty();
        }
    }


    private void ensurePrimaryAccountLinked(int userId, String primaryAccount) throws SQLException {
        if (userId <= 0 || primaryAccount == null || primaryAccount.isBlank()) {
            return;
        }

        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);

            try {
                int existingOwner = -1;

                String lockSql = """
                SELECT user_id
                FROM accounts
                WHERE account_number = ?
                FOR UPDATE
                """;

                try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
                    ps.setString(1, primaryAccount.trim());

                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            existingOwner = rs.getInt("user_id");

                            if (rs.wasNull()) {
                                existingOwner = 0;
                            }
                        }
                    }
                }

                if (existingOwner == 0) {
                    String updateSql = """
                    UPDATE accounts
                    SET user_id = ?
                    WHERE account_number = ?
                      AND user_id IS NULL
                    """;

                    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                        ps.setInt(1, userId);
                        ps.setString(2, primaryAccount.trim());
                        ps.executeUpdate();
                    }

                    existingOwner = userId;
                }

                if (existingOwner == userId) {
                    String holderSql = """
                    INSERT IGNORE INTO account_holders
                        (account_number, user_id, holder_role, holder_status)
                    VALUES (?, ?, 'PRIMARY', 'ACTIVE')
                    """;

                    try (PreparedStatement ps = conn.prepareStatement(holderSql)) {
                        ps.setString(1, primaryAccount.trim());
                        ps.setInt(2, userId);
                        ps.executeUpdate();
                    }
                }

                conn.commit();

            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    private List<String> getOwnedAccountNumbers(User user) throws SQLException {
        List<Map<String, Object>> accounts = getUserAccounts(user.getUserId(), user.getAccountNumber());
        List<String> nums = new ArrayList<>();
        for (Map<String, Object> a : accounts) {
            nums.add((String) a.get("accountNumber"));
        }
        return nums;
    }

    private String resolveOwnedAccountNumber(User user, String requested) throws SQLException {
        String target = (requested == null || requested.isBlank()) ? user.getAccountNumber() : requested.trim();
        if (!getOwnedAccountNumbers(user).contains(target)) {
            throw new SecurityException("Access denied: Account " + target + " does not belong to your profile.");
        }
        return target;
    }

    private Map<String, Object> getOwnedAccount(User user, String accountNumber) throws SQLException {
        String target = resolveOwnedAccountNumber(user, accountNumber);
        String sql = "SELECT account_number, account_holder_name, account_type, balance, interest_rate, status, created_at, operating_instruction "
                + "FROM accounts WHERE account_number = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, target);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return mapAccountRow(rs);
            }
        }
        throw new IllegalArgumentException("Account not found: " + target);
    }

    private Map<String, Object> getGoal(int userId, int goalId) throws SQLException {
        String sql = "SELECT goal_id, account_number, title, target_amount, current_amount, status, created_at "
                + "FROM savings_goals WHERE goal_id = ? AND user_id = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, goalId);
            ps.setInt(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return mapGoalRow(rs);
            }
        }
        throw new IllegalArgumentException("Savings goal not found.");
    }

    private void assertDirectOperationAllowed(Connection conn, int userId, String accountNumber) throws SQLException {
        String sql = "SELECT a.operating_instruction FROM accounts a JOIN account_holders h " +
                "ON h.account_number=a.account_number WHERE a.account_number=? AND h.user_id=? " +
                "AND h.holder_status='ACTIVE' FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountNumber);
            ps.setInt(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new SecurityException("Access denied: you are not an active holder of this account.");
                String mandate = rs.getString(1);
                if ("JOINTLY".equalsIgnoreCase(mandate)) {
                    throw new IllegalStateException("This account uses the JOINTLY mandate. Submit the transaction from the Joint Accounts workspace for the other holder's approval.");
                }
            }
        }
    }

    private AccountRow lockAccount(Connection conn, String accountNumber) throws SQLException {
        String sql = "SELECT account_holder_name, balance, status FROM accounts WHERE account_number = ? FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountNumber);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Account '" + accountNumber + "' does not exist.");
                }
                return new AccountRow(
                        rs.getString("account_holder_name"),
                        rs.getDouble("balance"),
                        rs.getString("status")
                );
            }
        }
    }

    private GoalRow lockGoal(Connection conn, int userId, int goalId) throws SQLException {
        String sql = "SELECT account_number, title, target_amount, current_amount FROM savings_goals WHERE goal_id = ? AND user_id = ? FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, goalId);
            ps.setInt(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Savings goal not found.");
                }
                return new GoalRow(
                        rs.getString("account_number"),
                        rs.getString("title"),
                        rs.getDouble("target_amount"),
                        rs.getDouble("current_amount")
                );
            }
        }
    }

    private void insertTransaction(Connection conn, String txnId, String accNum, String type, double amount,
                                   Timestamp dateTime, String status, String refAcc, String desc) throws SQLException {
        String sql = "INSERT INTO transactions (transaction_id, account_number, transaction_type, amount, date_time, status, reference_account, description) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, txnId);
            ps.setString(2, accNum);
            ps.setString(3, type);
            ps.setDouble(4, amount);
            ps.setTimestamp(5, dateTime);
            ps.setString(6, status);
            ps.setString(7, refAcc);
            ps.setString(8, desc);
            ps.executeUpdate();
        }
    }

    private Map<String, Object> buildTxnResult(String txnId, String type, String accountNumber, String targetAccount,
                                               double amount, double oldBalance, double newBalance,
                                               LocalDateTime timestamp, FraudAlert alert) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("transactionId", txnId);
        res.put("type", type);
        res.put("accountNumber", accountNumber);
        if (targetAccount != null) res.put("recipientAccount", targetAccount);
        res.put("amount", amount);
        res.put("previousBalance", roundMoney(oldBalance));
        res.put("newBalance", roundMoney(newBalance));
        res.put("timestamp", timestamp.format(TS_FMT));
        res.put("fraudAlert", alert == null ? null : mapFraudAlert(alert));
        return res;
    }

    private Map<String, Object> mapAccountRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        String num = rs.getString("account_number");
        m.put("accountNumber", num);
        m.put("maskedNumber", UserAuthentication.maskAccountNumber(num));
        m.put("accountHolderName", rs.getString("account_holder_name"));
        m.put("accountType", rs.getString("account_type"));
        m.put("balance", rs.getDouble("balance"));
        m.put("interestRate", rs.getDouble("interest_rate"));
        m.put("status", rs.getString("status"));
        try { m.put("operatingInstruction", rs.getString("operating_instruction")); } catch (SQLException ignored) { m.put("operatingInstruction", "EITHER_OR_SURVIVOR"); }
        Timestamp ts = rs.getTimestamp("created_at");
        m.put("createdAt", ts != null ? ts.toLocalDateTime().format(TS_FMT) : "");
        return m;
    }

    private Map<String, Object> mapTransactionRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transactionId", rs.getString("transaction_id"));
        m.put("accountNumber", rs.getString("account_number"));
        String type = rs.getString("transaction_type");
        m.put("transactionType", type);
        m.put("direction", isDebitType(type) ? "DEBIT" : "CREDIT");
        m.put("amount", rs.getDouble("amount"));
        Timestamp ts = rs.getTimestamp("date_time");
        m.put("dateTime", ts != null ? ts.toLocalDateTime().format(TS_FMT) : "");
        m.put("status", rs.getString("status"));
        m.put("referenceAccount", rs.getString("reference_account"));
        m.put("description", rs.getString("description"));
        return m;
    }

    private Map<String, Object> mapGoalRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        double target = rs.getDouble("target_amount");
        double current = rs.getDouble("current_amount");
        double pct = target > 0 ? Math.min(100.0, roundMoney((current / target) * 100.0)) : 0.0;
        m.put("goalId", rs.getInt("goal_id"));
        m.put("accountNumber", rs.getString("account_number"));
        m.put("title", rs.getString("title"));
        m.put("targetAmount", target);
        m.put("currentAmount", current);
        m.put("progressPercent", pct);
        m.put("status", rs.getString("status"));
        Timestamp ts = rs.getTimestamp("created_at");
        m.put("createdAt", ts != null ? ts.toLocalDateTime().format(TS_FMT) : "");
        return m;
    }

    private Map<String, Object> mapFraudAlert(FraudAlert alert) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("alertId", alert.getAlertId());
        m.put("transactionId", alert.getTransactionId());
        m.put("accountNumber", alert.getAccountNumber());
        m.put("amount", alert.getAmount());
        m.put("transactionTime", alert.getTransactionTime().format(TS_FMT));
        m.put("createdAt", alert.getCreatedAt().format(TS_FMT));
        m.put("reasons", alert.getReasons());
        m.put("reasonSummary", alert.getReasonSummary());
        m.put("riskScore", alert.getRiskScore());
        m.put("riskLevel", alert.getRiskLevel().name());
        m.put("status", alert.getStatus().name());
        m.put("statusLabel", alert.getStatus().getLabel());

        List<Map<String, Object>> hist = new ArrayList<>();
        for (FraudAlert.StatusChange c : alert.getHistory()) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("status", c.getStatus().name());
            h.put("statusLabel", c.getStatus().getLabel());
            h.put("changedAt", c.getChangedAt().format(TS_FMT));
            h.put("changedBy", c.getChangedBy());
            h.put("note", c.getNote());
            hist.add(h);
        }
        m.put("history", hist);
        return m;
    }

    private String generateUniqueAccountNumber() throws SQLException {
        while (true) {
            StringBuilder sb = new StringBuilder();
            sb.append(random.nextInt(9) + 1);
            for (int i = 0; i < 11; i++) sb.append(random.nextInt(10));
            String candidate = sb.toString();
            if (lookupAccount(candidate) == null) return candidate;
        }
    }

    private static double validatePositiveAmount(double amount) {
        if (!Double.isFinite(amount) || amount <= 0) {
            throw new IllegalArgumentException("Amount must be a positive number greater than zero.");
        }
        return roundMoney(amount);
    }

    private static double roundMoney(double val) {
        return BigDecimal.valueOf(val).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static boolean isDebitType(String type) {
        if (type == null) return false;
        String t = type.toUpperCase(Locale.ROOT);
        return t.equals("WITHDRAWAL") || t.equals("TRANSFER_DEBIT") || t.equals("GOAL_CONTRIBUTION");
    }

    private static String normalizeAccountType(String type) {
        if (type == null || type.isBlank()) return "Savings";
        String t = type.trim().toLowerCase(Locale.ROOT);
        return switch (t) {
            case "checking", "current" -> "Checking";
            case "fixed deposit", "fd", "fixed_deposit" -> "Fixed Deposit";
            default -> "Savings";
        };
    }

    private static String newTxnId(String prefix) {
        return prefix + "-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    }

    private static String csvCell(Object obj) {
        String s = obj == null ? "" : String.valueOf(obj);
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private record AccountRow(String holderName, double balance, String status) {}
    private record GoalRow(String accountNumber, String title, double targetAmount, double currentAmount) {}
}
