import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.sql.Connection;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * Built-in HTTP REST API and Static Web Server for SmartBank.
 * Serves both the modern web frontend and JSON API endpoints on port 8080.
 */
public class SmartBankWebServer {

    private final int port;
    private final UserAuthentication auth;
    private final BankingService banking;
    private final JointAccountService jointAccounts;
    private final Map<String, Integer> sessions = new ConcurrentHashMap<>();
    private final SecureRandom tokenRandom = new SecureRandom();
    private HttpServer server;

    public SmartBankWebServer(int port) {
        this.port = port;
        this.auth = new UserAuthentication();
        this.banking = new BankingService();
        this.jointAccounts = new JointAccountService();
        this.auth.ensureDemoUsers();
    }

    public static void main(String[] args) throws IOException {
        int port = 8080;
        String envPort = System.getenv("PORT");
        if (envPort != null && !envPort.isBlank()) {
            try { port = Integer.parseInt(envPort.trim()); } catch (NumberFormatException ignored) {}
        }
        if (args.length > 0) {
            try { port = Integer.parseInt(args[0].trim()); } catch (NumberFormatException ignored) {}
        }
        SmartBankWebServer app = new SmartBankWebServer(port);
        app.start();
        System.out.println("====================================================");
        System.out.println("  SMARTBANK WEB PORTAL & API SERVER IS RUNNING");
        System.out.println("  Open in browser: http://localhost:" + port);
        System.out.println("  Press Ctrl+C to stop.");
        System.out.println("====================================================");
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/api/", this::handleApi);
        server.createContext("/", this::handleStatic);
        server.start();
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    // -----------------------------------------------------------------
    // API Router
    // -----------------------------------------------------------------

    private void handleApi(HttpExchange ex) throws IOException {
        addCorsHeaders(ex.getResponseHeaders());
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            return;
        }

        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod().toUpperCase();
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

        try {
            // Public endpoints
            if (path.equals("/api/health") && method.equals("GET")) {
                handleHealth(ex);
                return;
            }
            if (path.equals("/api/auth/register") && method.equals("POST")) {
                handleRegister(ex);
                return;
            }
            if (path.equals("/api/auth/login") && method.equals("POST")) {
                handleLogin(ex);
                return;
            }
            if (path.equals("/api/auth/demo") && method.equals("POST")) {
                handleDemoLogin(ex);
                return;
            }
            if (path.equals("/api/auth/logout") && method.equals("POST")) {
                String token = extractBearerToken(ex);
                if (token != null) sessions.remove(token);
                sendJson(ex, 200, Map.of("message", "Logged out"));
                return;
            }

            // Authenticated endpoints
            User user = requireSessionUser(ex);
            if (user == null) {
                sendError(ex, 401, "Session expired or invalid. Please sign in.");
                return;
            }

            switch (path) {
                case "/api/auth/me" -> {
                    if (method.equals("GET")) {
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("user", userDto(user));
                        data.put("accounts", banking.getUserAccounts(user.getUserId(), user.getAccountNumber()));
                        data.put("analytics", banking.getAnalytics(user, null));
                        sendJson(ex, 200, data);
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/auth/profile" -> {
                    if (method.equals("PUT")) {
                        Map<String, Object> body = readJsonBody(ex);
                        User updated = auth.updateProfile(
                                user.getUserId(),
                                JsonUtil.str(body, "fullName"),
                                JsonUtil.str(body, "email"),
                                JsonUtil.str(body, "phone")
                        );
                        sendJson(ex, 200, Map.of("user", userDto(updated), "message", "Profile updated."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/auth/password" -> {
                    if (method.equals("PUT")) {
                        Map<String, Object> body = readJsonBody(ex);
                        auth.changePassword(
                                user.getUserId(),
                                JsonUtil.str(body, "currentPassword"),
                                JsonUtil.str(body, "newPassword"),
                                JsonUtil.str(body, "confirmPassword")
                        );
                        sendJson(ex, 200, Map.of("message", "Password updated successfully."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/joint-accounts" -> {
                    if (method.equals("GET")) {
                        sendJson(ex, 200, jointAccounts.dashboard(user));
                    } else if (method.equals("POST")) {
                        Map<String,Object> body = readJsonBody(ex);
                        sendJson(ex, 201, jointAccounts.createJointAccount(user,
                                JsonUtil.str(body, "inviteeEmail"), JsonUtil.str(body, "accountType"),
                                JsonUtil.str(body, "operatingInstruction"), JsonUtil.num(body, "initialDeposit", 0.0)));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/joint-accounts/invitations" -> {
                    if (method.equals("POST")) {
                        Map<String,Object> body = readJsonBody(ex);
                        sendJson(ex, 201, jointAccounts.inviteReplacementHolder(user,
                                JsonUtil.str(body, "accountNumber"), JsonUtil.str(body, "inviteeEmail")));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/joint-accounts/invitations/respond" -> {
                    if (method.equals("POST")) {
                        Map<String,Object> body = readJsonBody(ex);
                        sendJson(ex, 200, jointAccounts.respondInvitation(user,
                                (long) JsonUtil.num(body, "requestId", -1), JsonUtil.str(body, "decision")));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/joint-accounts/transactions" -> {
                    if (method.equals("POST")) {
                        Map<String,Object> body = readJsonBody(ex);
                        sendJson(ex, 200, jointAccounts.submitTransaction(user,
                                JsonUtil.str(body, "accountNumber"), JsonUtil.str(body, "type"),
                                JsonUtil.str(body, "recipientAccount"), JsonUtil.num(body, "amount", -1),
                                JsonUtil.str(body, "description")));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/joint-accounts/transactions/decision" -> {
                    if (method.equals("POST")) {
                        Map<String,Object> body = readJsonBody(ex);
                        sendJson(ex, 200, jointAccounts.decideTransaction(user,
                                JsonUtil.str(body, "requestId"), JsonUtil.str(body, "decision"), JsonUtil.str(body, "comments")));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/joint-accounts/holders/remove" -> {
                    if (method.equals("POST")) {
                        Map<String,Object> body = readJsonBody(ex);
                        jointAccounts.removeHolder(user, JsonUtil.str(body, "accountNumber"),
                                (int) JsonUtil.num(body, "holderUserId", -1));
                        sendJson(ex, 200, Map.of("message", "Holder access removed."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/accounts" -> {
                    if (method.equals("GET")) {
                        sendJson(ex, 200, Map.of("accounts", banking.getUserAccounts(user.getUserId(), user.getAccountNumber())));
                    } else if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> acc = banking.openAccount(
                                user,
                                JsonUtil.str(body, "accountType"),
                                JsonUtil.num(body, "initialDeposit", 0.0)
                        );
                        sendJson(ex, 201, Map.of("account", acc, "message", "New account opened successfully."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/accounts/status" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> acc = banking.updateAccountStatus(
                                user,
                                JsonUtil.str(body, "accountNumber"),
                                JsonUtil.str(body, "status")
                        );
                        sendJson(ex, 200, Map.of("account", acc, "message", "Account status updated."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/accounts/lookup" -> {
                    if (method.equals("GET")) {
                        Map<String, Object> found = banking.lookupAccount(query.get("accountNumber"));
                        if (found == null) sendError(ex, 404, "Account not found.");
                        else sendJson(ex, 200, found);
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/transactions/deposit" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> res = banking.deposit(
                                user,
                                JsonUtil.str(body, "accountNumber"),
                                JsonUtil.num(body, "amount", -1),
                                JsonUtil.str(body, "description")
                        );
                        sendJson(ex, 200, res);
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/transactions/withdraw" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> res = banking.withdraw(
                                user,
                                JsonUtil.str(body, "accountNumber"),
                                JsonUtil.num(body, "amount", -1),
                                JsonUtil.str(body, "description")
                        );
                        sendJson(ex, 200, res);
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/transactions/transfer" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> res = banking.transfer(
                                user,
                                JsonUtil.str(body, "fromAccount"),
                                JsonUtil.str(body, "toAccount"),
                                JsonUtil.num(body, "amount", -1),
                                JsonUtil.str(body, "description")
                        );
                        sendJson(ex, 200, res);
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/transactions" -> {
                    if (method.equals("GET")) {
                        int limit = 100;
                        if (query.containsKey("limit")) {
                            try { limit = Integer.parseInt(query.get("limit")); } catch (NumberFormatException ignored) {}
                        }
                        sendJson(ex, 200, Map.of("transactions", banking.getTransactions(
                                user,
                                query.get("accountNumber"),
                                query.get("type"),
                                query.get("status"),
                                query.get("search"),
                                limit
                        )));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/transactions/export" -> {
                    if (method.equals("GET")) {
                        String csv = banking.exportTransactionsCsv(user, query.get("accountNumber"));
                        byte[] bytes = csv.getBytes(StandardCharsets.UTF_8);
                        Headers h = ex.getResponseHeaders();
                        h.set("Content-Type", "text/csv; charset=utf-8");
                        h.set("Content-Disposition", "attachment; filename=\"smartbank-statement.csv\"");
                        ex.sendResponseHeaders(200, bytes.length);
                        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/analytics" -> {
                    if (method.equals("GET")) {
                        sendJson(ex, 200, banking.getAnalytics(user, query.get("accountNumber")));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/beneficiaries" -> {
                    if (method.equals("GET")) {
                        sendJson(ex, 200, Map.of("beneficiaries", banking.listBeneficiaries(user.getUserId())));
                    } else if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> b = banking.addBeneficiary(
                                user,
                                JsonUtil.str(body, "nickname"),
                                JsonUtil.str(body, "accountNumber"),
                                JsonUtil.str(body, "bankName")
                        );
                        sendJson(ex, 201, Map.of("beneficiary", b, "message", "Beneficiary saved."));
                    } else if (method.equals("DELETE")) {
                        int id = Integer.parseInt(query.getOrDefault("id", "0"));
                        banking.deleteBeneficiary(user.getUserId(), id);
                        sendJson(ex, 200, Map.of("message", "Beneficiary removed."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/goals" -> {
                    if (method.equals("GET")) {
                        sendJson(ex, 200, Map.of("goals", banking.listGoals(user.getUserId())));
                    } else if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> g = banking.createGoal(
                                user,
                                JsonUtil.str(body, "accountNumber"),
                                JsonUtil.str(body, "title"),
                                JsonUtil.num(body, "targetAmount", -1)
                        );
                        sendJson(ex, 201, Map.of("goal", g, "message", "Savings goal created."));
                    } else if (method.equals("DELETE")) {
                        int id = Integer.parseInt(query.getOrDefault("id", "0"));
                        banking.deleteGoal(user, id);
                        sendJson(ex, 200, Map.of("message", "Savings goal closed."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/goals/contribute" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> g = banking.contributeGoal(
                                user,
                                JsonUtil.integer(body, "goalId", 0),
                                JsonUtil.num(body, "amount", -1)
                        );
                        sendJson(ex, 200, Map.of("goal", g, "message", "Funds added to savings goal."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/goals/withdraw" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> g = banking.withdrawGoal(
                                user,
                                JsonUtil.integer(body, "goalId", 0),
                                JsonUtil.num(body, "amount", -1)
                        );
                        sendJson(ex, 200, Map.of("goal", g, "message", "Funds withdrawn from savings goal."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/fraud/overview" -> {
                    if (method.equals("GET")) {
                        sendJson(ex, 200, banking.getFraudOverview(user));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/fraud/review" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> alert = banking.reviewAlert(
                                user,
                                JsonUtil.str(body, "alertId"),
                                JsonUtil.str(body, "action"),
                                JsonUtil.str(body, "note"),
                                JsonUtil.bool(body, "freezeAccount", false)
                        );
                        sendJson(ex, 200, Map.of("alert", alert, "message", "Fraud alert status updated."));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/fraud/rules" -> {
                    if (method.equals("PUT")) {
                        Map<String, Object> body = readJsonBody(ex);
                        sendJson(ex, 200, banking.updateFraudRules(body));
                    } else sendMethodNotAllowed(ex);
                }
                case "/api/fraud/simulate" -> {
                    if (method.equals("POST")) {
                        Map<String, Object> body = readJsonBody(ex);
                        Map<String, Object> sim = banking.simulateFraud(
                                user,
                                JsonUtil.str(body, "accountNumber"),
                                JsonUtil.str(body, "type"),
                                JsonUtil.str(body, "targetAccount"),
                                JsonUtil.num(body, "amount", -1),
                                JsonUtil.integer(body, "repeatCount", 1)
                        );
                        sendJson(ex, 200, sim);
                    } else sendMethodNotAllowed(ex);
                }
                default -> sendError(ex, 404, "API endpoint not found: " + path);
            }
        } catch (AuthException | IllegalArgumentException e) {
            sendError(ex, 400, e.getMessage());
        } catch (SecurityException e) {
            sendError(ex, 403, e.getMessage());
        } catch (IllegalStateException e) {
            sendError(ex, 409, e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            sendError(ex, 500, "Server error: " + e.getMessage());
        }
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        Map<String, Object> health = new LinkedHashMap<>();
        try (Connection conn = DatabaseConnection.getConnection()) {
            health.put("status", "UP");
            health.put("database", conn.getMetaData().getDatabaseProductName() + " " + conn.getMetaData().getDatabaseProductVersion());
            health.put("schema", "bank_db");
            sendJson(ex, 200, health);
        } catch (Exception e) {
            health.put("status", "DEGRADED");
            health.put("error", e.getMessage());
            sendJson(ex, 503, health);
        }
    }

    private void handleRegister(HttpExchange ex) throws IOException, AuthException {
        Map<String, Object> body = readJsonBody(ex);
        User created = auth.register(
                JsonUtil.str(body, "fullName"),
                JsonUtil.str(body, "email"),
                JsonUtil.str(body, "phone"),
                JsonUtil.str(body, "username"),
                JsonUtil.str(body, "password"),
                JsonUtil.str(body, "confirmPassword")
        );
        String token = createSession(created.getUserId());
        sendJson(ex, 201, Map.of("token", token, "user", userDto(created), "message", "Account created successfully."));
    }

    private void handleLogin(HttpExchange ex) throws IOException, AuthException {
        Map<String, Object> body = readJsonBody(ex);
        User user = auth.authenticate(
                JsonUtil.str(body, "usernameOrEmail"),
                JsonUtil.str(body, "password")
        );
        String token = createSession(user.getUserId());
        sendJson(ex, 200, Map.of("token", token, "user", userDto(user)));
    }

    private void handleDemoLogin(HttpExchange ex) throws IOException, AuthException {
        auth.ensureDemoUsers();
        User demo = auth.findByUsernameOrEmail("alice_demo");
        if (demo == null) {
            throw new AuthException("Demo user is unavailable. Please register a new account.");
        }
        String token = createSession(demo.getUserId());
        sendJson(ex, 200, Map.of("token", token, "user", userDto(demo)));
    }

    // -----------------------------------------------------------------
    // Static Web Assets
    // -----------------------------------------------------------------

    private void handleStatic(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod()) && !"HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            sendError(ex, 405, "Method not allowed");
            return;
        }

        String rawPath = ex.getRequestURI().getPath();
        if (rawPath == null || rawPath.equals("/") || rawPath.isEmpty()) {
            rawPath = "/index.html";
        }
        if (rawPath.contains("..")) {
            sendError(ex, 403, "Forbidden");
            return;
        }

        String cleanRel = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        byte[] content = loadWebAsset(cleanRel);
        if (content == null && !cleanRel.contains(".")) {
            cleanRel = "index.html";
            content = loadWebAsset(cleanRel);
        }
        if (content == null) {
            byte[] notFound = "404 Not Found".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(404, notFound.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(notFound); }
            return;
        }

        ex.getResponseHeaders().set("Content-Type", contentTypeFor(cleanRel));
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(200, -1);
            return;
        }
        ex.sendResponseHeaders(200, content.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(content);
        }
    }

    private byte[] loadWebAsset(String relativePath) throws IOException {
        Path fsPath = Paths.get("src", "main", "resources", "web", relativePath).normalize();
        if (fsPath.startsWith(Paths.get("src", "main", "resources", "web")) && Files.isRegularFile(fsPath)) {
            return Files.readAllBytes(fsPath);
        }
        try (InputStream is = SmartBankWebServer.class.getResourceAsStream("/web/" + relativePath)) {
            if (is != null) {
                return is.readAllBytes();
            }
        }
        return null;
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private String createSession(int userId) {
        byte[] buf = new byte[24];
        tokenRandom.nextBytes(buf);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
        sessions.put(token, userId);
        return token;
    }

    private User requireSessionUser(HttpExchange ex) {
        String token = extractBearerToken(ex);
        if (token == null) return null;
        Integer userId = sessions.get(token);
        if (userId == null) return null;
        return auth.findById(userId);
    }

    private String extractBearerToken(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring(7).trim();
        }
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
        return query.get("token");
    }

    private Map<String, Object> userDto(User u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("userId", u.getUserId());
        m.put("fullName", u.getFullName());
        m.put("email", u.getEmail());
        m.put("phone", u.getPhone());
        m.put("username", u.getUsername());
        m.put("primaryAccountNumber", u.getAccountNumber());
        m.put("role", u.getRole());
        return m;
    }

    private Map<String, Object> readJsonBody(HttpExchange ex) throws IOException {
        byte[] bytes = ex.getRequestBody().readAllBytes();
        String body = new String(bytes, StandardCharsets.UTF_8);
        return JsonUtil.parseObject(body);
    }

    private void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] bytes = JsonUtil.stringify(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void sendError(HttpExchange ex, int status, String message) throws IOException {
        sendJson(ex, status, Map.of("error", message == null ? "Unexpected error" : message));
    }

    private void sendMethodNotAllowed(HttpExchange ex) throws IOException {
        sendError(ex, 405, "Method not allowed");
    }

    private void addCorsHeaders(Headers h) {
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) return map;
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static String contentTypeFor(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (path.endsWith(".json")) return "application/json; charset=utf-8";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }
}
