package attendance;

/**
 * Attendance rules shared by the dashboard and CSV reports.
 * Present and late both count as attended. The threshold is 75%.
 */
public record AttendanceStats(int present, int late, int absent) {

    public AttendanceStats {
        if (present < 0 || late < 0 || absent < 0) {
            throw new IllegalArgumentException("Counts cannot be negative.");
        }
    }

    public int total() {
        return present + late + absent;
    }

    public int attended() {
        return present + late;
    }

    public boolean hasSessions() {
        return total() > 0;
    }

    public double percentage() {
        if (!hasSessions()) {
            throw new IllegalStateException("No sessions yet.");
        }
        return 100.0 * attended() / total();
    }

    public boolean isAtRisk() {
        return hasSessions() && 4L * attended() < 3L * total();
    }

    public int classesToRecover() {
        // Find the smallest x such that (attended + x)/(total + x) >= 3/4.
        return Math.toIntExact(Math.max(0L, 3L * total() - 4L * attended()));
    }

    public int safeSkips() {
        // Find how many future absences still leave attendance at or above 75%.
        return Math.toIntExact(Math.max(0L, (4L * attended() - 3L * total()) / 3));
    }
}
