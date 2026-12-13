/**
 * Simple user model. Passwords are never stored in plain text:
 * only a salted SHA-256 hash is kept.
 */
public class User {
    private final int userId;
    private final String fullName;
    private final String email;
    private final String phone;
    private final String username;
    private final String passwordHash;
    private final String salt;
    private final String accountNumber;
    private final String role;
    private double balance;

    public User(String fullName, String email, String phone, String username,
                String passwordHash, String salt, String accountNumber, double balance) {
        this(0, fullName, email, phone, username, passwordHash, salt, accountNumber, "CUSTOMER", balance);
    }

    public User(int userId, String fullName, String email, String phone, String username,
                String passwordHash, String salt, String accountNumber, String role, double balance) {
        this.userId = userId;
        this.fullName = fullName;
        this.email = email;
        this.phone = phone;
        this.username = username;
        this.passwordHash = passwordHash;
        this.salt = salt;
        this.accountNumber = accountNumber;
        this.role = (role == null || role.isBlank()) ? "CUSTOMER" : role;
        this.balance = balance;
    }

    public int getUserId()           { return userId; }
    public String getFullName()      { return fullName; }
    public String getEmail()         { return email; }
    public String getPhone()         { return phone; }
    public String getUsername()      { return username; }
    public String getPasswordHash()  { return passwordHash; }
    public String getSalt()          { return salt; }
    public String getAccountNumber() { return accountNumber; }
    public String getRole()          { return role; }
    public double getBalance()       { return balance; }

    // Banking Operations module (other team member) can use this to update balance.
    public void setBalance(double balance) { this.balance = balance; }
}
