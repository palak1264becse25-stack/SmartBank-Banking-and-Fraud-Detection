
import dao.AccountDAO;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Core authentication service: persistent MySQL user store, validation, login-state (session)
 * management and access control.
 *
 * Other modules should call requireLogin() before any banking operation and
 * getCurrentUser() to find out which account the operation belongs to.
 */
public class UserAuthentication {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern PHONE_PATTERN = Pattern.compile("^[6-9][0-9]{9}$");
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_]{4,20}$");
    private static final Pattern NAME_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z .'-]{1,49}$");

    private final Map<String, User> usersByUsername = new HashMap<>();
    private final Map<String, User> usersByEmail = new HashMap<>();
    private final SecureRandom random = new SecureRandom();

    // Login state (session) for console flow
    private User currentUser = null;

    // ---------------------------------------------------------------
    // Field validators (return null when valid, otherwise an error message)
    // ---------------------------------------------------------------

    public String validateFullName(String name) {
        if (isBlank(name)) return "Full name is required.";
        if (!NAME_PATTERN.matcher(name.trim()).matches())
            return "Full name must be 2-50 characters and contain only letters, spaces, . ' or -.";
        return null;
    }

    public String validateEmail(String email) {
        if (isBlank(email)) return "Email address is required.";
        if (!EMAIL_PATTERN.matcher(email.trim()).matches())
            return "Invalid email format (example: name@example.com).";
        if (usersByEmail.containsKey(normalizeEmail(email)) || existsInDb("email", normalizeEmail(email)))
            return "This email address is already registered.";
        return null;
    }

    public String validatePhone(String phone) {
        if (isBlank(phone)) return "Phone number is required.";
        if (!PHONE_PATTERN.matcher(phone.trim()).matches())
            return "Phone number must be a valid 10-digit number starting with 6-9.";
        return null;
    }

    public String validateUsername(String username) {
        if (isBlank(username)) return "Username is required.";
        if (!USERNAME_PATTERN.matcher(username.trim()).matches())
            return "Username must be 4-20 characters: letters, digits or underscore only.";
        if (usersByUsername.containsKey(normalizeUsername(username)) || existsInDb("username", normalizeUsername(username)))
            return "This username is already taken.";
        return null;
    }

    public String validatePassword(String password) {
        if (isBlank(password)) return "Password is required.";
        if (password.length() < 8) return "Password must be at least 8 characters long.";
        if (!password.matches(".*[A-Z].*")) return "Password must contain an uppercase letter.";
        if (!password.matches(".*[a-z].*")) return "Password must contain a lowercase letter.";
        if (!password.matches(".*[0-9].*")) return "Password must contain a digit.";
        if (!password.matches(".*[^A-Za-z0-9].*")) return "Password must contain a special character.";
        return null;
    }

    public String validateConfirmPassword(String password, String confirm) {
        if (isBlank(confirm)) return "Please confirm your password.";
        if (!confirm.equals(password)) return "Password and confirm password do not match.";
        return null;
    }

    // ---------------------------------------------------------------
    // Registration
    // ---------------------------------------------------------------

    /**
     * Registers a new user after validating every field and persists both user & bank account in MySQL.
     * @return the newly created user
     * @throws AuthException with a user-friendly message if anything is invalid
     */
    public synchronized User register(String fullName, String email, String phone,
                                      String username, String password,
                                      String confirmPassword) throws AuthException {
        return registerWithRole(fullName, email, phone, username, password, confirmPassword, "CUSTOMER", 0.0);
    }

    public synchronized User registerWithRole(String fullName, String email, String phone,
                                              String username, String password,
                                              String confirmPassword, String role,
                                              double initialBalance) throws AuthException {
        String error;
        if ((error = validateFullName(fullName)) != null) throw new AuthException(error);
        if ((error = validateEmail(email)) != null) throw new AuthException(error);
        if ((error = validatePhone(phone)) != null) throw new AuthException(error);
        if ((error = validateUsername(username)) != null) throw new AuthException(error);
        if ((error = validatePassword(password)) != null) throw new AuthException(error);
        if ((error = validateConfirmPassword(password, confirmPassword)) != null)
            throw new AuthException(error);

        String salt = generateSalt();
        String hash = hashPassword(password, salt);
        String accountNumber = generateUniqueAccountNumber();
        String cleanName = fullName.trim();
        String cleanEmail = normalizeEmail(email);
        String cleanPhone = phone.trim();
        String cleanUsername = normalizeUsername(username);
        String cleanRole = isBlank(role) ? "CUSTOMER" : role.trim().toUpperCase();

        int userId = 0;
        try (Connection conn = DatabaseConnection.getConnection()) {
            conn.setAutoCommit(false);
            try {
                String insertUser = "INSERT INTO users (full_name, email, phone, username, password_hash, salt, primary_account_number, role) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
                try (PreparedStatement ps = conn.prepareStatement(insertUser, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, cleanName);
                    ps.setString(2, cleanEmail);
                    ps.setString(3, cleanPhone);
                    ps.setString(4, cleanUsername);
                    ps.setString(5, hash);
                    ps.setString(6, salt);
                    ps.setString(7, accountNumber);
                    ps.setString(8, cleanRole);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (keys.next()) {
                            userId = keys.getInt(1);
                        }
                    }
                }

                String insertAccount = "INSERT INTO accounts (account_number, account_holder_name, user_id, account_type, balance, interest_rate, status) "
                        + "VALUES (?, ?, ?, 'Savings', ?, 3.50, 'ACTIVE')";
                try (PreparedStatement ps = conn.prepareStatement(insertAccount)) {
                    ps.setString(1, accountNumber);
                    ps.setString(2, cleanName);
                    ps.setInt(3, userId);
                    ps.setDouble(4, Math.max(0.0, initialBalance));
                    ps.executeUpdate();
                }

                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new AuthException("Could not create your account in MySQL. Details: " + e.getMessage());
        }

        User user = new User(userId, cleanName, cleanEmail, cleanPhone, cleanUsername,
                hash, salt, accountNumber, cleanRole, Math.max(0.0, initialBalance));
        usersByUsername.put(cleanUsername, user);
        usersByEmail.put(cleanEmail, user);
        return user;
    }

    // ---------------------------------------------------------------
    // Login / logout / session
    // ---------------------------------------------------------------

    /**
     * Logs in using username OR email plus password (console single-session mode).
     */
    public synchronized User login(String usernameOrEmail, String password) throws AuthException {
        User user = authenticate(usernameOrEmail, password);
        currentUser = user;
        return user;
    }

    /**
     * Verifies credentials against MySQL (or in-memory cache) without mutating console session state.
     * Ideal for multi-user HTTP API sessions.
     */
    public User authenticate(String usernameOrEmail, String password) throws AuthException {
        if (isBlank(usernameOrEmail) || isBlank(password))
            throw new AuthException("Username/email and password are required.");

        String key = usernameOrEmail.trim();
        User user = findByUsernameOrEmail(key);

        if (user == null || !hashPassword(password, user.getSalt()).equals(user.getPasswordHash()))
            throw new AuthException("Incorrect username/email or password.");

        return user;
    }

    public User findByUsernameOrEmail(String usernameOrEmail) {
        if (isBlank(usernameOrEmail)) return null;
        String key = usernameOrEmail.trim();
        String norm = key.toLowerCase();
        User cached = key.contains("@") ? usersByEmail.get(norm) : usersByUsername.get(norm);
        if (cached != null) return cached;

        String sql = "SELECT user_id, full_name, email, phone, username, password_hash, salt, primary_account_number, role "
                + "FROM users WHERE " + (key.contains("@") ? "LOWER(email)" : "LOWER(username)") + " = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, norm);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    User loaded = mapUser(rs);
                    usersByUsername.put(normalizeUsername(loaded.getUsername()), loaded);
                    usersByEmail.put(normalizeEmail(loaded.getEmail()), loaded);
                    return loaded;
                }
            }
        } catch (SQLException e) {
            System.err.println("[WARN] Failed to look up user in MySQL: " + e.getMessage());
        }
        return null;
    }

    public User findById(int userId) {
        if (userId <= 0) return null;
        String sql = "SELECT user_id, full_name, email, phone, username, password_hash, salt, primary_account_number, role "
                + "FROM users WHERE user_id = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    User loaded = mapUser(rs);
                    usersByUsername.put(normalizeUsername(loaded.getUsername()), loaded);
                    usersByEmail.put(normalizeEmail(loaded.getEmail()), loaded);
                    return loaded;
                }
            }
        } catch (SQLException e) {
            System.err.println("[WARN] Failed to load user by ID: " + e.getMessage());
        }
        return null;
    }

    public synchronized User updateProfile(int userId, String fullName, String email, String phone) throws AuthException {
        String err;
        if ((err = validateFullName(fullName)) != null) throw new AuthException(err);
        if (isBlank(email) || !EMAIL_PATTERN.matcher(email.trim()).matches()) {
            throw new AuthException("Invalid email format (example: name@example.com).");
        }
        if ((err = validatePhone(phone)) != null) throw new AuthException(err);

        String cleanName = fullName.trim();
        String cleanEmail = normalizeEmail(email);
        String cleanPhone = phone.trim();

        try (Connection conn = DatabaseConnection.getConnection()) {
            String checkEmail = "SELECT user_id FROM users WHERE LOWER(email) = ? AND user_id <> ?";
            try (PreparedStatement ps = conn.prepareStatement(checkEmail)) {
                ps.setString(1, cleanEmail);
                ps.setInt(2, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) throw new AuthException("This email address is already registered.");
                }
            }

            String sql = "UPDATE users SET full_name = ?, email = ?, phone = ? WHERE user_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, cleanName);
                ps.setString(2, cleanEmail);
                ps.setString(3, cleanPhone);
                ps.setInt(4, userId);
                ps.executeUpdate();
            }

            // Keep holder name synced on accounts owned by this user
            String accSql = "UPDATE accounts SET account_holder_name = ? WHERE user_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(accSql)) {
                ps.setString(1, cleanName);
                ps.setInt(2, userId);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new AuthException("Could not update profile: " + e.getMessage());
        }

        usersByUsername.clear();
        usersByEmail.clear();
        return findById(userId);
    }

    public synchronized void changePassword(int userId, String currentPassword, String newPassword, String confirmPassword) throws AuthException {
        User existing = findById(userId);
        if (existing == null) throw new AuthException("User account not found.");
        if (isBlank(currentPassword) || !hashPassword(currentPassword, existing.getSalt()).equals(existing.getPasswordHash())) {
            throw new AuthException("Current password is incorrect.");
        }
        String err;
        if ((err = validatePassword(newPassword)) != null) throw new AuthException(err);
        if ((err = validateConfirmPassword(newPassword, confirmPassword)) != null) throw new AuthException(err);

        String newSalt = generateSalt();
        String newHash = hashPassword(newPassword, newSalt);
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement("UPDATE users SET password_hash = ?, salt = ? WHERE user_id = ?")) {
            ps.setString(1, newHash);
            ps.setString(2, newSalt);
            ps.setInt(3, userId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new AuthException("Could not update password: " + e.getMessage());
        }
        usersByUsername.clear();
        usersByEmail.clear();
    }

    /** Seeds a demo customer account if the users table has no rows yet, for instant exploration. */
    public synchronized void ensureDemoUsers() {
        try (Connection conn = DatabaseConnection.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users")) {
            if (rs.next() && rs.getInt(1) == 0) {
                registerWithRole("Alice Smith", "alice@smartbank.io", "9876543210",
                        "alice_demo", "SmartBank@1", "SmartBank@1", "ADMIN", 25000.00);
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized void logout() {
        currentUser = null;
    }

    public synchronized boolean isLoggedIn() {
        return currentUser != null;
    }

    /** The user associated with the current session (null if not logged in). */
    public synchronized User getCurrentUser() {
        return currentUser;
    }

    /**
     * Access control gate. Call this at the start of EVERY banking operation.
     * @throws AuthException if nobody is logged in
     */
    public synchronized User requireLogin() throws AuthException {
        if (currentUser == null)
            throw new AuthException("Access denied. Please log in to perform banking operations.");
        return currentUser;
    }

    // ---------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------

    /** Shows only the last 4 digits, e.g. XXXXXXXX1234. */
    public static String maskAccountNumber(String accountNumber) {
        if (accountNumber == null || accountNumber.length() <= 4) return accountNumber;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < accountNumber.length() - 4; i++) sb.append('X');
        return sb.append(accountNumber.substring(accountNumber.length() - 4)).toString();
    }

    private User mapUser(ResultSet rs) throws SQLException {
        return new User(
                rs.getInt("user_id"),
                rs.getString("full_name"),
                rs.getString("email"),
                rs.getString("phone"),
                rs.getString("username"),
                rs.getString("password_hash"),
                rs.getString("salt"),
                rs.getString("primary_account_number"),
                rs.getString("role"),
                0.0
        );
    }

    private boolean existsInDb(String column, String value) {
        String sql = "SELECT 1 FROM users WHERE LOWER(" + column + ") = ?";
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }

    private String generateUniqueAccountNumber() {
        while (true) {
            StringBuilder sb = new StringBuilder();
            sb.append(random.nextInt(9) + 1); // no leading zero
            for (int i = 0; i < 11; i++) sb.append(random.nextInt(10));
            String candidate = sb.toString();
            boolean taken = false;
            for (User u : usersByUsername.values()) {
                if (u.getAccountNumber().equals(candidate)) { taken = true; break; }
            }
            if (!taken) {
                try {
                    taken = AccountDAO.accountExists(candidate);
                } catch (SQLException ignored) {
                }
            }
            if (!taken) return candidate;
        }
    }

    private String generateSalt() {
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt);
    }

    private String hashPassword(String password, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt.getBytes(StandardCharsets.UTF_8));
            byte[] hash = md.digest(password.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase();
    }

    private static String normalizeUsername(String username) {
        return username.trim().toLowerCase();
    }
}
