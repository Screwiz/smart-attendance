package attendance;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import org.apache.commons.csv.CSVPrinter;

/**
 * CSV of active students below 75% in their active enrolled subjects.
 */
final class LowAttendanceCsvReport implements App.Exportable {

    @Override
    public void writeTo(Connection c, CSVPrinter csv)
            throws SQLException, IOException {

        csv.printRecord("subject", "student", "attended", "total",
                "percentage", "classes_to_recover");

        var rows = Db.rows(c, """
            SELECT m.code, a.student,
                   COUNT(*) FILTER (WHERE a.status = 'P'),
                   COUNT(*) FILTER (WHERE a.status = 'L'),
                   COUNT(*) FILTER (WHERE a.status = 'A')
            FROM marks a
            JOIN meetings m ON m.id = a.meeting
            JOIN courses c ON c.code = m.code AND c.active
            JOIN users u ON u.login = a.student AND u.active
            JOIN enroll e ON e.code = m.code AND e.student = a.student
            GROUP BY m.code, a.student
            ORDER BY m.code, a.student
            """);

        for (String[] row : rows) {
            AttendanceStats stats = new AttendanceStats(
                    Integer.parseInt(row[2]),
                    Integer.parseInt(row[3]),
                    Integer.parseInt(row[4])
            );

            if (stats.isAtRisk()) {
                csv.printRecord(
                        spreadsheetText(row[0]),
                        spreadsheetText(row[1]),
                        stats.attended(),
                        stats.total(),
                        String.format(Locale.ROOT, "%.1f", stats.percentage()),
                        stats.classesToRecover()
                );
            }
        }
    }

    private static String spreadsheetText(String value) {
        return value.matches("^[=+@-].*") ? "'" + value : value;
    }
}
