package attendance;

import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class Db {
    private Db() {}

    static String requiredSetting(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Missing Render environment variable: " + name);
        }
        return value;
    }

    static Connection open() throws SQLException {
        return DriverManager.getConnection(
                requiredSetting("DB_URL"),
                requiredSetting("DB_USER"),
                requiredSetting("DB_PASSWORD"));
    }

    // An interface lets different operations use the same transaction code.
    interface Work<T> {
        T run(Connection c) throws Exception;
    }

    static <T> T transaction(Work<T> job) throws Exception {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            try {
                T result = job.run(c);
                c.commit();
                return result;
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    static PreparedStatement statement(Connection c, String sql, Object... args)
            throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
        return p;
    }

    static int update(Connection c, String sql, Object... args)
            throws SQLException {
        try (PreparedStatement p = statement(c, sql, args)) {
            return p.executeUpdate();
        }
    }

    // Rows use strings to keep the small project's display code simple.
    static List<String[]> rows(Connection c, String sql, Object... args)
            throws SQLException {
        List<String[]> out = new ArrayList<>();
        try (PreparedStatement p = statement(c, sql, args);
             ResultSet r = p.executeQuery()) {
            int n = r.getMetaData().getColumnCount();
            while (r.next()) {
                String[] row = new String[n];
                for (int i = 0; i < n; i++) row[i] = r.getString(i + 1);
                out.add(row);
            }
        }
        return out;
    }

    static String first(Connection c, String sql, Object... args)
            throws SQLException {
        var result = rows(c, sql, args);
        return result.isEmpty() ? null : result.get(0)[0];
    }

    static void init() throws Exception {
        Files.createDirectories(Path.of(DIR));
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("""
                CREATE TABLE IF NOT EXISTS users(
                  login VARCHAR(60) PRIMARY KEY,
                  fullname VARCHAR(100) NOT NULL,
                  kind VARCHAR(10) NOT NULL,
                  pw VARCHAR(180) NOT NULL,
                  active BOOLEAN DEFAULT TRUE NOT NULL
                )""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS courses(
                  code VARCHAR(30) PRIMARY KEY,
                  title VARCHAR(100) NOT NULL,
                  teacher VARCHAR(60) NOT NULL REFERENCES users(login),
                  active BOOLEAN DEFAULT TRUE NOT NULL
                )""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS enroll(
                  code VARCHAR(30) REFERENCES courses(code),
                  student VARCHAR(60) REFERENCES users(login),
                  PRIMARY KEY(code,student)
                )""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS meetings(
                  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                  code VARCHAR(30) NOT NULL REFERENCES courses(code),
                  dayheld DATE NOT NULL,
                  UNIQUE(code,dayheld)
                )""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS marks(
                  meeting BIGINT REFERENCES meetings(id),
                  student VARCHAR(60) REFERENCES users(login),
                  status CHAR(1) NOT NULL CHECK(status IN ('P','A','L')),
                  PRIMARY KEY(meeting,student)
                )""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS overrides(
                  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                  meeting BIGINT NOT NULL,
                  student VARCHAR(60) NOT NULL,
                  actor VARCHAR(60) NOT NULL,
                  old_status CHAR(1) NOT NULL,
                  new_status CHAR(1) NOT NULL,
                  reason VARCHAR(250) NOT NULL,
                  changed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )""");

            if (first(c, "SELECT login FROM users WHERE kind='ADMIN'") == null) {
                String pw = System.getenv("ADMIN_PASSWORD");
                if (pw == null || pw.length() < 12)
                    throw new IllegalStateException(
                        "Set ADMIN_PASSWORD to at least 12 characters on first run.");
                account(c, "admin", "Administrator", "ADMIN", pw);
            }
        }
    }

    static void account(Connection c, String login, String name,
                        String role, String password) throws Exception {
        if (!login.matches("[A-Za-z0-9_.-]{1,60}") ||
            name.isBlank() || name.length() > 100 ||
            !Set.of("ADMIN","PROF","STUDENT").contains(role) ||
            password.length() < 8 || password.length() > 128)
            throw new IllegalArgumentException(
                "Check username, name, role and password (8–128 characters).");

        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String stored = Base64.getEncoder().encodeToString(salt) + ":" +
                Base64.getEncoder().encodeToString(derive(password, salt));
        update(c, "INSERT INTO users(login,fullname,kind,pw) VALUES(?,?,?,?)",
                login, name, role, stored);
    }

    static byte[] derive(String pw, byte[] salt) throws Exception {
        var spec = new PBEKeySpec(pw.toCharArray(), salt, 210000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    static boolean matches(String pw, String stored) throws Exception {
        String[] pair = stored.split(":");
        return MessageDigest.isEqual(Base64.getDecoder().decode(pair[1]),
                derive(pw, Base64.getDecoder().decode(pair[0])));
    }
}
