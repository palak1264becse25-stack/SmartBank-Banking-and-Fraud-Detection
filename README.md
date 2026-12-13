# SmartBank – Integrated Core Java Project

This project combines the three uploaded team modules (authentication, MySQL banking operations, and fraud detection) with the account model and DAO layer reconstructed from the user's earlier SmartBank work.

## Requirements
- JDK 25 (the Maven compiler release is set to 25)
- MySQL Server
- Maven 3.9+
- IntelliJ IDEA

## Configure MySQL
1. Start MySQL Server.
2. Open `src/main/resources/db.properties` and set `db.user` and `db.password` to your local MySQL credentials.
3. Run `database/schema.sql` in MySQL Workbench or the MySQL CLI. The application also creates the core banking tables when it connects and adds the `user_id` and `interest_rate` compatibility columns to an existing `accounts` table.
4. The schema seeds test accounts `1001`, `1002`, and `1003` for the banking-operations demo.

The unified database is named `bank_db`. The reconstructed DAO's original `createAccount(int, String, BigDecimal, BigDecimal)` API now writes to this shared `accounts` table, alongside the submitted banking-operations module.

## Run

### Option 1: Web Portal & REST API (Frontend + Backend)
Run `./run-web.sh` (or run `SmartBankWebServer.java` in IntelliJ IDEA, or `mvn clean compile exec:java`), then open:
- **http://localhost:8080**

### Option 2: Console CLI
Run `Main.java` in IntelliJ IDEA (option 4 inside `Main` also launches the Web Portal).

## Integrated & Upgraded Features
- **Web Frontend (`src/main/resources/web/`)**: Responsive single-page banking portal (Auth, Overview + 7-day SVG cashflow chart, Multi-Account & Freeze controls, ACID Transfers with live recipient lookup, Searchable Ledger & CSV Statement export, Savings Goals / Pots, Saved Beneficiaries, Fraud Shield queue + Rule Tuner + Live Simulator, Profile & Password settings).
- **Persistent MySQL Auth (`UserAuthentication.java`)**: Registration, login, profile updates, and password changes are persisted in MySQL `users`.
- **Persistent Fraud Detection (`JdbcAlertRepository.java`)**: Alerts and review audit history persist in `fraud_alerts` and `fraud_alert_history`, and recent transactions are preloaded into `TransactionMonitor` on startup.
- **Built-in HTTP REST Server (`SmartBankWebServer.java` + `BankingService.java`)**: Zero external web framework dependencies (uses Java 25 `jdk.httpserver`).

## Project structure
- `src/main/java/` – application, authentication, banking operations, `BankingService`, `SmartBankWebServer`, `JsonUtil`
- `src/main/java/models/` – `user` and `Account` domain models
- `src/main/java/dao/` – JDBC `AccountDAO`
- `src/main/java/com/smartbank/fraud/` – fraud detection module & `JdbcAlertRepository`
- `src/main/resources/web/` – HTML/CSS/JS SmartBank frontend
- `src/main/resources/db.properties` – MySQL configuration
- `database/schema.sql` – unified database schema and sample accounts
