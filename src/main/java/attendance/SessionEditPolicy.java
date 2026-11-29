package attendance;

import java.time.LocalDate;

public final class SessionEditPolicy {
    private SessionEditPolicy() {}

    public static boolean isLocked(LocalDate sessionDate, LocalDate today) {
        return !today.isBefore(sessionDate.plusDays(14));
    }
}
