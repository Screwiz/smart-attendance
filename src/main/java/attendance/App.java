package attendance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import com.google.zxing.*;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.sun.net.httpserver.*;
import org.apache.commons.csv.*;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

public class App {
    static final int PORT = Integer.parseInt(
            System.getenv().getOrDefault("PORT", "8080"));
    static final String BASE = System.getenv().getOrDefault("PUBLIC_URL",
            "http://localhost:" + PORT).replaceAll("/+$", "");
    static final ZoneId ZONE = ZoneId.of(System.getenv()
            .getOrDefault("APP_ZONE", "UTC"));
    static final SecureRandom RANDOM = new SecureRandom();

    record Session(String user, String csrf, Instant expires) {}
    record Ticket(long meeting, Instant expires) {}
        static abstract class User {
        private final String login;
        private final String name;
        private final String role;

        User(String login, String name, String role) {
            this.login = login;
            this.name = name;
            this.role = role;
        }

        final String login() { return login; }
        final String name()  { return name; }
        final String role()  { return role; }

        abstract String renderDashboard(Connection c, Session s) throws Exception;
    }

    static final class AdminUser extends User {
        AdminUser(String login, String name) {
            super(login, name, "ADMIN");
        }

        @Override
        String renderDashboard(Connection c, Session s) throws Exception {
            return admin(c, s);
        }
    }

    static final class ProfessorUser extends User {
        ProfessorUser(String login, String name) {
            super(login, name, "PROF");
        }

        @Override
        String renderDashboard(Connection c, Session s) throws Exception {
            return professor(c, s, this);
        }
    }

    static final class StudentUser extends User {
        StudentUser(String login, String name) {
            super(login, name, "STUDENT");
        }

        @Override
        String renderDashboard(Connection c, Session s) throws Exception {
            return student(c, this);
        }
    }

    static User createUser(String login, String name, String role) {
        return switch (role) {
            case "ADMIN"   -> new AdminUser(login, name);
            case "PROF"    -> new ProfessorUser(login, name);
            case "STUDENT" -> new StudentUser(login, name);
            default -> throw new IllegalArgumentException("Unknown account role.");
        };
    }

    static final Map<String,Session> sessions = new ConcurrentHashMap<>();
    static final Map<String,Ticket> tickets = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        Db.init();
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", App::handle);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("Smart Attendance listening on port " + PORT);
    }
    static synchronized void writeAudit(String event, String login) {
        String line = Instant.now() + " | " + event + " | user=" + login;

        try {
            Files.writeString(
                    Path.of("audit.log"),
                    line + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            // A log-file problem should not break login or undo a saved edit.
            System.err.println("Could not write audit.log: " + e.getMessage());
        }
    }
    static String token() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&","&amp;").replace("<","&lt;")
                .replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;");
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static void need(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    static Map<String,String> params(String text) {
        Map<String,String> out = new HashMap<>();
        if (text == null || text.isEmpty()) return out;
        for (String field : text.split("&")) {
            String[] kv = field.split("=", 2);
            out.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                kv.length == 2 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return out;
    }

    static String cookie(HttpExchange x) {
        String all = x.getRequestHeaders().getFirst("Cookie");
        if (all != null)
            for (String item : all.split(";")) {
                String s = item.trim();
                if (s.startsWith("sid=")) return s.substring(4);
            }
        return "";
    }

    static void cookie(HttpExchange x, String value, int seconds) {
        x.getResponseHeaders().add("Set-Cookie", "sid=" + value +
            "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + seconds +
            (BASE.startsWith("https://") ? "; Secure" : ""));
    }

    static void send(HttpExchange x, int code, String type, byte[] bytes)
            throws IOException {
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = x.getResponseBody()) { out.write(bytes); }
    }

    static void page(HttpExchange x, int code, String body) throws IOException {
                String headline = switch (x.getRequestURI().getPath()) {
            case "/display" -> "Scan to check in";
            case "/roll" -> "Roll call";
            case "/check" -> "Class check-in";
            default -> "Campus attendance";
        };
        String html = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <meta name="theme-color" content="#101221">
              <title>Rollcall — Smart Attendance</title>
              <style>
                :root {
                  color-scheme: dark;
                  --bg: #101221;
                  --card: #1a1d30;
                  --field: #121525;
                  --line: #383c54;
                  --text: #f4f2ff;
                  --muted: #b5b7ce;
                  --lilac: #c4b2ff;
                  --mint: #87ebc6;
                  --amber: #ffd089;
                  --rose: #ffadba;
                }

                * { box-sizing: border-box; }
                body {
                  margin: 0;
                  min-height: 100vh;
                  color: var(--text);
                  font: 1rem/1.55 system-ui, -apple-system, "Segoe UI", sans-serif;
                  background:
                    radial-gradient(ellipse at 85% 0%, #30264c 0, transparent 35rem),
                    var(--bg);
                }
                .shell {
                  width: min(100% - 2rem, 920px);
                  margin: 0 auto;
                  padding: 1.4rem 0 4rem;
                }

                /* One consistent identity across all three roles */
                .brandbar {
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  gap: 1rem;
                  padding-bottom: 1.1rem;
                  border-bottom: 1px solid var(--line);
                }
                .brand {
                  display: inline-flex;
                  align-items: center;
                  gap: .65rem;
                  font-size: 1.25rem;
                  font-weight: 850;
                  letter-spacing: -.05em;
                  color: var(--text);
                  text-decoration: none;
                }
                .brandmark {
                  display: grid;
                  place-items: center;
                  width: 2.15rem;
                  height: 2.15rem;
                  border-radius: .7rem;
                  background: var(--mint);
                  color: #11271e;
                  font-size: 1.3rem;
                  transform: rotate(-6deg);
                }
                .brandnote, .eyebrow {
                  font-size: .72rem;
                  font-weight: 750;
                  letter-spacing: .12em;
                  text-transform: uppercase;
                }
                .brandnote { color: var(--muted); }
                .hero { padding: clamp(1.8rem, 5vw, 3.6rem) 0 1rem; }
                .eyebrow { margin: 0 0 .4rem; color: var(--mint); }
                h1 {
                  margin: 0;
                  font-size: clamp(2.4rem, 7vw, 4.6rem);
                  line-height: 1;
                  letter-spacing: -.075em;
                }
                h1 span { color: var(--lilac); }
                h2 { margin: 1.6rem 0 .7rem; font-size: 1.55rem; letter-spacing: -.045em; }
                h3, h4 { margin: .3rem 0 .75rem; letter-spacing: -.025em; }
                h3 { font-size: 1.2rem; }
                p { margin: .7rem 0; }
                small { color: var(--muted); }
                a { color: var(--lilac); text-underline-offset: .2em; }

                /* Cards remain compact enough for a full class roster */
                section, article {
                  margin: 1rem 0;
                  padding: clamp(1rem, 3vw, 1.55rem);
                  background: var(--card);
                  border: 1px solid var(--line);
                  border-radius: 1.1rem;
                }
                section > h2:first-child { margin-top: 0; }
                article {
                  border-left: 3px solid var(--lilac);
                  box-shadow: 0 8px 24px #08091433;
                }
                article > p:first-of-type b {
                  display: inline-block;
                  font-size: 1.25rem;
                  font-variant-numeric: tabular-nums;
                }
                strong { color: var(--rose); }
                details {
                  margin-top: 1rem;
                  padding-top: .8rem;
                  border-top: 1px solid var(--line);
                }
                summary { color: var(--lilac); font-weight: 650; cursor: pointer; }
                details h4:not(:first-child) { margin-top: 1.25rem; }

                /* P / A / L remain readable even without color */
                .chip {
                  display: inline-grid;
                  place-items: center;
                  min-width: 1.85rem;
                  height: 1.85rem;
                  margin: .12rem 0;
                  border-radius: .55rem;
                  font-size: .84rem;
                  font-weight: 800;
                }
                .P { background: #193e34; color: var(--mint); }
                .A { background: #472b38; color: var(--rose); }
                .L { background: #443622; color: var(--amber); }
                div:has(> progress) {
                  display: grid;
                  grid-template-columns: 4rem minmax(3rem, 14rem) 2rem;
                  align-items: center;
                  gap: .7rem;
                  margin: .4rem 0;
                  color: var(--muted);
                  font-size: .9rem;
                  font-variant-numeric: tabular-nums;
                }
                progress {
                  appearance: none;
                  width: 100%;
                  height: .55rem;
                  border: 0;
                  border-radius: 1rem;
                  overflow: hidden;
                  color: var(--mint);
                  background: #31354a;
                }
                progress::-webkit-progress-bar { background: #31354a; }
                progress::-webkit-progress-value { background: var(--mint); border-radius: 1rem; }
                progress::-moz-progress-bar { background: var(--mint); border-radius: 1rem; }

                /* Forms, touch targets, and visible keyboard focus */
                form {
                  display: flex;
                  align-items: flex-end;
                  flex-wrap: wrap;
                  gap: .65rem;
                  margin: .75rem 0;
                }
                label {
                  display: grid;
                  gap: .3rem;
                  color: var(--muted);
                  font-size: .86rem;
                  font-weight: 600;
                }
                input, select, textarea, button { font: inherit; }
                input:not([type=hidden]), select, textarea {
                  min-width: 0;
                  max-width: 100%;
                  padding: .65rem .8rem;
                  border: 1px solid #494e69;
                  border-radius: .65rem;
                  background: var(--field);
                  color: var(--text);
                  font-size: 1rem;
                }
                textarea { width: 100%; min-height: 8rem; resize: vertical; }
                button {
                  min-height: 2.75rem;
                  padding: .65rem 1rem;
                  border: 0;
                  border-radius: .7rem;
                  background: var(--lilac);
                  color: #211833;
                  font-weight: 750;
                  cursor: pointer;
                }
                button:hover { background: #d5c9ff; }
                button:active { transform: translateY(1px); }
                :focus-visible { outline: 3px solid var(--mint); outline-offset: 3px; }
                form[action="/logout"] button,
                form[action="/toggle"] button,
                form[action="/archive"] button {
                  min-height: 2.3rem;
                  padding: .35rem .75rem;
                  color: var(--muted);
                  background: transparent;
                  border: 1px solid var(--line);
                  font-size: .85rem;
                }
                form[action="/login"] {
                  display: grid;
                  max-width: 25rem;
                  gap: 1rem;
                }
                section:has(form[action="/login"]) {
                  max-width: 30rem;
                  border-top: 3px solid var(--mint);
                }
                form[action="/login"] button { margin-top: .3rem; }
                ol { padding-left: 2rem; }
                li { padding: .45rem .2rem; border-bottom: 1px solid var(--line); }

                /* Keep a white quiet zone around the QR for phone cameras */
                img { display: block; max-width: 100%; height: auto; }
                img[src^="/qr.png"] {
                  padding: .75rem;
                  background: white;
                  border-radius: .9rem;
                }
                @media (max-width: 560px) {
                  .shell { width: calc(100% - 1.25rem); }
                  .brandnote { font-size: .62rem; }
                  form > label, form > textarea { width: 100%; }
                  form > button { max-width: 100%; }
                  .hero { padding-bottom: .5rem; }
                }
              </style>
            </head>
            <body>
              <div class="shell">
                <header class="brandbar">
                  <a class="brand" href="/" aria-label="Rollcall home">
                    <span class="brandmark" aria-hidden="true">✓</span> Rollcall
                  </a>
                  <span class="brandnote">Campus edition</span>
                </header>
                <main>
                  <div class="hero">
                    <p class="eyebrow">Smart Attendance</p>
                                        <h1>PAGE_HEADLINE<span>.</span></h1>
                  </div>
                        """.replace("PAGE_HEADLINE", headline) + body + "</main></div></body></html>";
        send(x, code, "text/html; charset=utf-8",
                html.getBytes(StandardCharsets.UTF_8));
    }

    static void go(HttpExchange x, String path) throws IOException {
        x.getResponseHeaders().set("Location", path);
        x.sendResponseHeaders(303, -1);
        x.close();
    }

    static String hidden(String key, String value) {
        return "<input type='hidden' name='" + key + "' value='" + esc(value) + "'>";
    }

    static String form(String action, Session s) {
        return "<form method='post' action='" + action + "'>" +
                hidden("csrf", s.csrf());
    }

    static String input(String key, String label) {
        return "<label>" + label + " <input required name='" + key +
                "'></label> ";
    }

    static String btn(String caption) {
        return "<button>" + caption + "</button></form>";
    }

    static String options(String... choices) {
        StringBuilder b = new StringBuilder();
        for (String v : choices) b.append("<option>").append(esc(v)).append("</option>");
        return b.toString();
    }

    static String loginPage(String ticket) {
        return "<section><h2>Sign in</h2><form method='post' action='/login'>" +
            hidden("ticket", ticket) + input("login", "Username") +
            "<label>Password <input required type='password' name='pw'></label>" +
            btn("Sign in") + "</section>";
    }

    static LocalDate today() { return LocalDate.now(ZONE); }

    static void handle(HttpExchange x) throws IOException {
        try {
            x.getResponseHeaders().set("Cache-Control", "no-store");
          x.getResponseHeaders().set("Referrer-Policy", "same-origin");
            x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            x.getResponseHeaders().set("X-Frame-Options", "DENY");

            String path = x.getRequestURI().getPath();
            boolean post = x.getRequestMethod().equals("POST");
            need(post || x.getRequestMethod().equals("GET"), "Unsupported method.");
            Map<String,String> p = params(x.getRequestURI().getRawQuery());
            if (post) {
                String origin = x.getRequestHeaders().getFirst("Origin");
                need(origin == null || BASE.equals(origin), "Unexpected form origin.");
                byte[] body = x.getRequestBody().readNBytes(100_001);
                need(body.length <= 100_000, "Form too large. Import a smaller batch.");
                p = params(new String(body, StandardCharsets.UTF_8));
            }

            String sid = cookie(x);
            Instant now = Instant.now();
            sessions.values().removeIf(v -> !v.expires().isAfter(now));
            tickets.values().removeIf(v -> !v.expires().isAfter(now));
            Session s = sessions.get(sid);

            try (Connection c = Db.open()) {
                if (post && path.equals("/login")) {
                    String login = p.getOrDefault("login","");
                    String hash = Db.first(c,
                        "SELECT pw FROM users WHERE login=? AND active", login);
                    String pw = p.getOrDefault("pw","");
                    if (hash == null || pw.length() > 128 || !Db.matches(pw, hash)) {
                        page(x, 401, "<p>Incorrect login or inactive account.</p>" +
                                loginPage(p.getOrDefault("ticket","")));
                        return;
                    }
                    String id = token();
                    sessions.remove(sid);
                    sessions.put(id, new Session(login, token(), now.plusSeconds(14400)));
                    cookie(x, id, 14400);
                    writeAudit("LOGIN_SUCCESS", login);
                    String t = p.getOrDefault("ticket","");
                    go(x, t.isEmpty() ? "/" : "/check?t=" + enc(t));
                    return;
                }
                if (s == null) {
                    page(x, 200, loginPage(path.equals("/check")
                            ? p.getOrDefault("t","") : ""));
                    return;
                }
                var found = Db.rows(c,
                    "SELECT fullname,kind FROM users WHERE login=? AND active", s.user());
                if (found.isEmpty()) {
                    sessions.remove(sid); go(x, "/"); return;
                }
                User u = createUser(s.user(), found.get(0)[0], found.get(0)[1]);
                if (post) {
                    need(s.csrf().equals(p.get("csrf")), "Form expired. Reload the page.");
                    if (path.equals("/logout")) {
                        sessions.remove(sid); cookie(x, "", 0); go(x, "/"); return;
                    }
                   String dest = action(path, p, u);

if (path.equals("/override")) {
    writeAudit("ATTENDANCE_OVERRIDE", u.login());
}

go(x, dest);
                    return;
                }

                String top = "<p>" + esc(u.name()) + " · " + esc(u.role()) +
                    " · <a href='/'>Dashboard</a></p>" +
                    form("/logout", s) + btn("Sign out");

                if (path.equals("/")) {
                 String body = u.renderDashboard(c, s);
                    page(x, 200, top + body);
                } else if (path.equals("/roll")) {
                    long id = Long.parseLong(p.getOrDefault("id","0"));
                    page(x, 200, top + roll(c, s, u, id, p.get("who")));
                } else if (path.equals("/display") || path.equals("/qr.png")) {
                    long id = Long.parseLong(p.getOrDefault("id","0"));
                    String[] m = owned(c, u, id);
                    need(LocalDate.parse(m[1]).equals(today()), "QR is for today only.");
                    if (path.equals("/display")) {
                        x.getResponseHeaders().set("Refresh", "30");
                        page(x, 200, top + "<h2>" + esc(m[0]) + " · scan to check in</h2>" +
                            "<img width='320' alt='Attendance QR' src='/qr.png?id=" + id +
                            "'><p>Refreshes every 30 seconds. Sign in before scanning " +
                            "for the quickest check-in.</p>");
                    } else {
                        String t = token();
                        tickets.put(t, new Ticket(id, now.plusSeconds(60)));
                        send(x, 200, "image/png", qr(BASE + "/check?t=" + t));
                    }
                } else if (path.equals("/check")) {
                    need(u.role().equals("STUDENT"), "Use a student account.");
                    String t = p.getOrDefault("t","");
                    Ticket ticket = live(t);
                    String subject = Db.first(c, """
                        SELECT c.title FROM meetings m JOIN courses c ON c.code=m.code
                        JOIN marks a ON a.meeting=m.id WHERE m.id=? AND a.student=?
                        AND c.active AND m.dayheld=?
                        """, ticket.meeting(), u.login(), today());
                    need(subject != null, "You are not on this session's roster.");
                    page(x, 200, top + "<h2>Check in: " + esc(subject) + "</h2>" +
                        form("/check", s) + hidden("t", t) + btn("Confirm my attendance"));
                } else if (path.equals("/export")) {
                    need(u.role().equals("ADMIN"), "Admin only.");
                    exportCsv(x, c);
                } else page(x, 404, "<p>Page not found. <a href='/'>Home</a></p>");
            }
        } catch (IllegalArgumentException | SQLException e) {
            String msg = e instanceof SQLException
                    ? "Database rejected the change. Check IDs, duplicates and field lengths."
                    : e.getMessage();
            page(x, 400, "<h2>Could not complete request</h2><p>" + esc(msg) +
                    "</p><a href='/'>Back to dashboard</a>");
        } catch (Exception e) {
            e.printStackTrace();
            page(x, 500, "<p>Unexpected error. Check the application log.</p>");
        } finally { x.close(); }
    }

    static String student(Connection c, User u) throws Exception {
        StringBuilder b = new StringBuilder("<h2>My subjects</h2>");
        var courses = Db.rows(c, """
            SELECT c.code,c.title FROM courses c JOIN enroll e ON e.code=c.code
            WHERE e.student=? AND c.active ORDER BY c.code
            """, u.login());
        if (courses.isEmpty()) b.append("<p>No subjects assigned yet.</p>");
        for (var row : courses)
            b.append("<article><h3>").append(esc(row[0])).append(" · ")
             .append(esc(row[1])).append("</h3>")
             .append(Reports.summary(Reports.history(c,row[0],u.login())))
             .append("</article>");
        return b.toString();
    }

    static String professor(Connection c, Session s, User u) throws Exception {
        StringBuilder b = new StringBuilder("<h2>My teaching subjects</h2>");
        for (var course : Db.rows(c,
                "SELECT code,title FROM courses WHERE teacher=? AND active ORDER BY code",
                u.login())) {
            String code = course[0];
            b.append("<article><h3>").append(esc(code)).append(" · ")
             .append(esc(course[1])).append("</h3>")
             .append(form("/open",s)).append(hidden("code",code))
             .append(btn("Open today's roll call"));
            for (var m : Db.rows(c,
                    "SELECT id,dayheld FROM meetings WHERE code=? ORDER BY dayheld DESC",
                    code))
                b.append("<a href='/roll?id=").append(m[0]).append("'>")
                 .append(m[1]).append("</a> &nbsp; ");
            b.append("<details><summary>Student warnings and analytics</summary>");
            for (var r : Db.rows(c, """
                    SELECT u.login,u.fullname FROM enroll e JOIN users u ON u.login=e.student
                    WHERE e.code=? AND u.active ORDER BY u.fullname
                    """, code))
                b.append("<h4>").append(esc(r[1])).append("</h4>")
                 .append(Reports.summary(Reports.history(c,code,r[0])));
            b.append("</details></article>");
        }
        return b.toString();
    }

    static String[] owned(Connection c, User u, long id) throws Exception {
        need(u.role().equals("PROF"), "Professor only.");
        var r = Db.rows(c, """
            SELECT c.code,m.dayheld FROM meetings m JOIN courses c ON c.code=m.code
            WHERE m.id=? AND c.teacher=? AND c.active
            """, id, u.login());
        need(!r.isEmpty(), "Session not found in your active subjects.");
        return r.get(0);
    }

    static String roll(Connection c, Session s, User u, long id, String who)
            throws Exception {
        var m = owned(c,u,id);
        boolean locked = !LocalDate.parse(m[1]).plusDays(14).isAfter(today());
        StringBuilder b = new StringBuilder("<h2>Roll call · " + esc(m[0]) +
                " · " + m[1] + "</h2>");
        if (locked) b.append("<p><strong>Locked. Contact the admin for a correction.</strong></p>");
        else {
            if (LocalDate.parse(m[1]).equals(today()))
                b.append("<p><a target='_blank' rel='noopener' href='/display?id=")
                 .append(id).append("'>Show live QR on projector</a></p>");
            b.append(form("/all",s)).append(hidden("id", ""+id))
             .append(btn("Mark all present"))
             .append("<small>This replaces every mark in this session with P.</small>");
        }

        var roster = Db.rows(c, """
            SELECT a.student,u.fullname,a.status FROM marks a JOIN users u ON u.login=a.student
            WHERE meeting=? ORDER BY a.student
            """, id);
        if (roster.isEmpty()) return b + "<p>Empty roster.</p>";
        int index = 0;
        for (int i=0;i<roster.size();i++)
            if (roster.get(i)[0].equals(who)) index=i;
        String[] current = roster.get(index);
        String next = roster.get(Math.min(index+1,roster.size()-1))[0];
        if (!locked) {
            b.append("<section><h3>Keyboard roll call</h3><p>")
             .append(esc(current[1])).append(" · currently ").append(current[2])
             .append("</p>").append(form("/mark",s))
             .append(hidden("id",""+id)).append(hidden("student",current[0]))
             .append(hidden("next",next))
             .append("<label>Status <select autofocus name='status'>")
             .append(options(current[2])).append(options("P","A","L"))
             .append("</select></label>").append(btn("Save and next"))
             .append("<small>With the status box focused, type P/A/L or use ↑/↓. ")
             .append("Tab to Save and press Enter. Focus returns to the next ")
             .append("student's status box.</small></section>");
        }

        b.append("<ol>");
        for (var r : roster)
            b.append("<li><a href='/roll?id=").append(id).append("&amp;who=")
             .append(enc(r[0])).append("'>").append(esc(r[1])).append("</a> · ")
             .append(esc(r[0])).append(" · <b>").append(r[2]).append("</b></li>");
        return b.append("</ol>").toString();
    }

    static String admin(Connection c, Session s) throws Exception {
        StringBuilder b = new StringBuilder("<h2>Administration</h2>");
        b.append("<section><h3>People</h3>").append(form("/user",s))
         .append(input("login","Username")).append(input("name","Full name"))
         .append("<select name='role'>").append(options("STUDENT","PROF"))
         .append("</select><label>Initial password <input required type='password' name='pw'></label>")
         .append(btn("Create account"));
                for (var r : Db.rows(c,
                "SELECT login,fullname,kind,active FROM users WHERE kind<>'ADMIN' ORDER BY login")) {
            boolean active = "true".equalsIgnoreCase(r[3]) || "t".equalsIgnoreCase(r[3]);
            String buttonText = active ? "Deactivate" : "Reactivate";

            b.append(form("/toggle", s));
            b.append(hidden("login", r[0]));
            b.append(esc(r[0] + " · " + r[1] + " · " + r[2] + " "));
            b.append(btn(buttonText));
        }
        b.append("</section><section><h3>Subjects and enrollment</h3>")
         .append(form("/course",s)).append(input("code","Subject code"))
         .append(input("title","Title")).append(input("teacher","Professor username"))
         .append(btn("Add subject")).append(form("/enroll",s))
         .append(input("code","Subject code")).append(input("student","Student username"))
         .append(btn("Enroll student"));
        for (var r : Db.rows(c,"SELECT code,title,teacher FROM courses WHERE active ORDER BY code"))
            b.append(form("/archive",s)).append(hidden("code",r[0]))
             .append(esc(String.join(" · ",r))).append(" ").append(btn("Archive subject"));
        b.append("</section><section><h3>CSV tools</h3>")
         .append("<p>Paste a CSV file's contents. Header: <code>login,name,role,password</code>. ")
         .append("Use STUDENT or PROF. Maximum 100 accounts per batch.</p>")
         .append(form("/import",s)).append("<textarea required name='csv'></textarea><br>")
         .append(btn("Import accounts")).append("<a href='/export'>Download attendance.csv</a>")
         .append("</section><section><h3>Special correction</h3>")
         .append("<p>Find the meeting ID and student username in the attendance export.</p>")
         .append(form("/override",s)).append(input("id","Meeting ID"))
         .append(input("student","Student username")).append("<select name='status'>")
         .append(options("P","A","L")).append("</select>")
         .append(input("reason","Reason")).append(btn("Apply and log override"));
        b.append("<details><summary>Recent overrides</summary>");
        for (var r : Db.rows(c, """
            SELECT meeting,student,old_status,new_status,reason,actor,changed_at
            FROM overrides ORDER BY id DESC LIMIT 20
            """))
            b.append("<p>").append(esc(String.join(" · ",r))).append("</p>");
        return b.append("</details></section>").toString();
    }

    static Ticket live(String t) {
        Ticket ticket = tickets.get(t);
        need(ticket != null && ticket.expires().isAfter(Instant.now()),
                "QR expired. Scan the latest code on the projector.");
        return ticket;
    }

    // Serialize small demo writes so two people opening today's class
    // cannot both create a roster, and attendance edits have a clear order.
    static synchronized String action(String path, Map<String,String> p, User u)
            throws Exception {
        return Db.transaction(c -> {
            String code = p.getOrDefault("code","").trim();
            String student = p.getOrDefault("student","");
            String status = p.getOrDefault("status","");
            switch (path) {
                case "/open" -> {
                    need(u.role().equals("PROF") && Db.first(c,
                        "SELECT code FROM courses WHERE code=? AND teacher=? AND active",
                        code,u.login()) != null, "Not your active subject.");
                    String id = Db.first(c,
                        "SELECT id FROM meetings WHERE code=? AND dayheld=?",code,today());
                    if (id == null) {
                        need(Db.first(c, """
                            SELECT e.student FROM enroll e JOIN users u ON u.login=e.student
                            WHERE e.code=? AND u.active LIMIT 1
                            """, code) != null, "Enroll students before opening attendance.");
                        Db.update(c,"INSERT INTO meetings(code,dayheld) VALUES(?,?)",code,today());
                        id = Db.first(c,"SELECT id FROM meetings WHERE code=? AND dayheld=?",
                                code,today());
                        Db.update(c, """
                            INSERT INTO marks(meeting,student,status)
                            SELECT ?,e.student,'A' FROM enroll e JOIN users u ON u.login=e.student
                            WHERE e.code=? AND u.active
                            """,Long.parseLong(id),code);
                    }
                    return "/roll?id="+id;
                }
                case "/all", "/mark" -> {
                    long id = Long.parseLong(p.getOrDefault("id","0"));
                    var m = owned(c,u,id);
                    need(LocalDate.parse(m[1]).plusDays(14).isAfter(today()),
                            "Session locked. An admin override is required.");
                    if (path.equals("/all"))
                        Db.update(c,"UPDATE marks SET status='P' WHERE meeting=?",id);
                    else {
                        need(Set.of("P","A","L").contains(status),"Invalid status.");
                        need(Db.update(c,"UPDATE marks SET status=? WHERE meeting=? AND student=?",
                                status,id,student)==1,"Student not on roster.");
                    }
                    return "/roll?id="+id+"&who="+enc(p.getOrDefault("next",""));
                }
                case "/check" -> {
                    need(u.role().equals("STUDENT"),"Students only.");
                    long id = live(p.getOrDefault("t","")).meeting();
                    need(Db.first(c,"""
                        SELECT m.id FROM meetings m JOIN courses c ON c.code=m.code
                        JOIN marks a ON a.meeting=m.id WHERE m.id=? AND m.dayheld=?
                        AND c.active AND a.student=?
                        """,id,today(),u.login()) != null,"Not on this session's roster.");
                    // Scanning twice cannot add a second mark or turn L into P.
                    Db.update(c,"UPDATE marks SET status='P' WHERE meeting=? AND student=? AND status='A'",
                            id,u.login());
                    return "/";
                }
                default -> need(u.role().equals("ADMIN"),"Admin only.");
            }

            switch (path) {
                case "/user" -> {
                    String role = p.getOrDefault("role","");
                    need(Set.of("STUDENT","PROF").contains(role),"Invalid role.");
                    Db.account(c,p.getOrDefault("login",""),p.getOrDefault("name",""),
                            role,p.getOrDefault("pw",""));
                }
                case "/toggle" -> Db.update(c,
                    "UPDATE users SET active=NOT active WHERE login=? AND kind<>'ADMIN'",
                    p.getOrDefault("login",""));
                case "/course" -> {
                    String teacher = p.getOrDefault("teacher","");
                    String title = p.getOrDefault("title","").trim();
                    need(code.matches("[A-Za-z0-9_-]{1,30}") && !title.isBlank(),
                            "Use a subject code without spaces and enter a title.");
                    need(Db.first(c,"SELECT login FROM users WHERE login=? AND kind='PROF' AND active",
                            teacher)!=null,"Active professor not found.");
                    Db.update(c,"INSERT INTO courses(code,title,teacher) VALUES(?,?,?)",
                            code,title,teacher);
                }
                case "/archive" -> Db.update(c,"UPDATE courses SET active=FALSE WHERE code=?",code);
                case "/enroll" -> {
                    need(Db.first(c,"SELECT login FROM users WHERE login=? AND kind='STUDENT' AND active",
                            student)!=null,"Active student not found.");
                    need(Db.first(c,"SELECT code FROM courses WHERE code=? AND active",
                            code)!=null,"Active subject not found.");
                    Db.update(c,"INSERT INTO enroll(code,student) VALUES(?,?)",code,student);
                }
                case "/override" -> {
                    long id = Long.parseLong(p.getOrDefault("id","0"));
                    String reason = p.getOrDefault("reason","").trim();
                    need(!reason.isEmpty() && reason.length()<=250 &&
                            Set.of("P","A","L").contains(status),"Enter a status and a short reason.");
                    String old = Db.first(c,"SELECT status FROM marks WHERE meeting=? AND student=?",
                            id,student);
                    need(old!=null,"Attendance record not found.");
                    Db.update(c,"UPDATE marks SET status=? WHERE meeting=? AND student=?",
                            status,id,student);
                    Db.update(c, """
                        INSERT INTO overrides(meeting,student,actor,old_status,new_status,reason)
                        VALUES(?,?,?,?,?,?)
                        """,id,student,u.login(),old,status,reason);
                }
                case "/import" -> {
                    CSVFormat fmt = CSVFormat.DEFAULT.builder().setHeader()
                            .setSkipHeaderRecord(true).setIgnoreEmptyLines(true).build();
                    try (CSVParser parser = fmt.parse(new StringReader(p.getOrDefault("csv","")))) {
                        need(parser.getHeaderNames().equals(List.of("login","name","role","password")),
                                "CSV header must be login,name,role,password.");
                        int n=0;
                        for (CSVRecord r : parser) {
                            need(++n<=100 && r.size()==4,"Invalid CSV row or batch too large.");
                            need(Set.of("STUDENT","PROF").contains(r.get("role")),
                                    "CSV role must be STUDENT or PROF.");
                            Db.account(c,r.get("login"),r.get("name"),r.get("role"),r.get("password"));
                        }
                        need(n>0,"CSV has no accounts.");
                    }
                }
                default -> throw new IllegalArgumentException("Unknown action.");
            }
            return "/";
        });
    }

    static byte[] qr(String text) throws Exception {
        BitMatrix bits = new QRCodeWriter().encode(text,BarcodeFormat.QR_CODE,320,320);
        BufferedImage image = new BufferedImage(320,320,BufferedImage.TYPE_INT_RGB);
        for (int y=0;y<320;y++)
            for (int x=0;x<320;x++)
                image.setRGB(x,y,bits.get(x,y)?0x000000:0xffffff);
        var out = new ByteArrayOutputStream();
        ImageIO.write(image,"png",out);
        return out.toByteArray();
    }

      interface Exportable {
        void writeTo(Connection c, CSVPrinter csv) throws SQLException, IOException;
    }

    static final class AttendanceCsvReport implements Exportable {
        @Override
        public void writeTo(Connection c, CSVPrinter csv)
                throws SQLException, IOException {

            csv.printRecord("meeting_id", "subject", "date", "student", "status");

            for (String[] row : Db.rows(c, """
                    SELECT m.id, m.code, m.dayheld, a.student, a.status
                    FROM marks a
                    JOIN meetings m ON m.id = a.meeting
                    ORDER BY m.dayheld, m.code, a.student
                    """)) {

                // Prevent spreadsheet apps from treating IDs as formulas.
                for (int i = 0; i < row.length; i++) {
                    if (row[i].matches("^[=+@-].*")) {
                        row[i] = "'" + row[i];
                    }
                }

                csv.printRecord((Object[]) row);
            }
        }
    }

        interface Exportable {
        void writeTo(Connection c, CSVPrinter csv) throws SQLException, IOException;
    }

    static final class AttendanceCsvReport implements Exportable {
        @Override
        public void writeTo(Connection c, CSVPrinter csv)
                throws SQLException, IOException {

            csv.printRecord("meeting_id", "subject", "date", "student", "status");

            for (String[] row : Db.rows(c, """
                    SELECT m.id, m.code, m.dayheld, a.student, a.status
                    FROM marks a
                    JOIN meetings m ON m.id = a.meeting
                    ORDER BY m.dayheld, m.code, a.student
                    """)) {

                // Keep spreadsheet programs from treating IDs as formulas.
                for (int i = 0; i < row.length; i++) {
                    if (row[i].matches("^[=+@-].*")) {
                        row[i] = "'" + row[i];
                    }
                }

                csv.printRecord((Object[]) row);
            }
        }
    }

    static void exportCsv(HttpExchange x, Connection c) throws Exception {
        Exportable report = new AttendanceCsvReport();
        StringWriter out = new StringWriter();

        try (CSVPrinter csv = new CSVPrinter(out, CSVFormat.DEFAULT)) {
            report.writeTo(c, csv);
        }

        x.getResponseHeaders().set(
                "Content-Disposition",
                "attachment; filename=\"attendance.csv\""
        );

        send(x, 200, "text/csv; charset=utf-8",
                out.toString().getBytes(StandardCharsets.UTF_8));
    }
}
