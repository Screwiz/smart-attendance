package attendance;

import java.sql.Connection;
import java.util.List;
import java.util.Locale;

final class Reports {
    private Reports() {}

    // Input is newest first. Each row contains one status.
    static String summary(List<String[]> history) {
        int present = 0;
        int late = 0;
        int absent = 0;

        for (String[] row : history) {
            switch (row[0]) {
                case "P" -> present++;
                case "L" -> late++;
                case "A" -> absent++;
                default -> throw new IllegalArgumentException(
                        "Unknown attendance status: " + row[0]);
            }
        }

        AttendanceStats stats = new AttendanceStats(present, late, absent);
        if (!stats.hasSessions()) {
            return "<p>No sessions yet.</p>";
        }

        StringBuilder trend = new StringBuilder();
        for (int i = Math.min(7, history.size()) - 1; i >= 0; i--) {
            String status = history.get(i)[0];
            trend.append("<span class='chip ").append(status).append("'>")
                 .append(status).append("</span> ");
        }

        String advice = stats.isAtRisk()
                ? "Attend the next " + stats.classesToRecover()
                    + " consecutive class(es) to recover."
                : "You can miss " + stats.safeSkips()
                    + " additional class(es) and stay at or above 75%.";

        return "<p><b>" + stats.attended() + "/" + stats.total() + " attended · "
                + String.format(Locale.ROOT, "%.1f%%", stats.percentage())
                + "</b> — "
                + (stats.isAtRisk() ? "<strong>Below 75%</strong>" : "On target")
                + "</p><p>" + advice + "</p>"
                + bar("Present", stats.present(), stats.total())
                + bar("Late", stats.late(), stats.total())
                + bar("Absent", stats.absent(), stats.total())
                + "<p>Recent sessions, oldest → newest: " + trend + "</p>";
    }

    static String bar(String label, int n, int total) {
        return "<div>" + label + " <progress value='" + n + "' max='" +
                total + "'></progress> " + n + "</div>";
    }

    static List<String[]> history(Connection c, String code, String user)
            throws Exception {
        return Db.rows(c, """
            SELECT a.status FROM marks a JOIN meetings m ON m.id=a.meeting
            WHERE m.code=? AND a.student=? ORDER BY m.dayheld DESC
            """, code, user);
    }
}
