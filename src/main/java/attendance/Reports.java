package attendance;

import java.sql.Connection;
import java.util.*;

final class Reports {
    private Reports() {}

    // Input is newest first. Each row contains one status: P, A, or L.
    static String summary(List<String[]> history) {
        int total = history.size();
        if (total == 0) return "<p>No sessions yet.</p>";

        int present = 0, late = 0;
        for (String[] row : history) {
            if ("P".equals(row[0])) present++;
            if ("L".equals(row[0])) late++;
        }
        int attended = present + late;
        int absent = total - attended;
        boolean low = 4 * attended < 3 * total;

        // (attended + x)/(total + x) >= 3/4
        int recover = Math.max(0, 3 * total - 4 * attended);
        // attended/(total + x) >= 3/4
        int safe = Math.max(0, (4 * attended - 3 * total) / 3);

        StringBuilder trend = new StringBuilder();
        for (int i = Math.min(7, total) - 1; i >= 0; i--) {
            String status = history.get(i)[0];
            trend.append("<span class='chip ").append(status).append("'>")
                 .append(status).append("</span> ");
        }

        return "<p><b>" + attended + "/" + total + " attended · " +
            String.format(Locale.ROOT, "%.1f%%", 100.0 * attended / total) +
            "</b> — " + (low ? "<strong>Below 75%</strong>" : "On target") +
            "</p><p>" + (low ? "Attend the next " + recover +
            " consecutive class(es) to recover." : "You can miss " + safe +
            " additional class(es) and stay at or above 75%.") +
            "</p>" + bar("Present", present, total) + bar("Late", late, total) +
            bar("Absent", absent, total) +
            "<p>Recent sessions, oldest → newest: " + trend + "</p>";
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
