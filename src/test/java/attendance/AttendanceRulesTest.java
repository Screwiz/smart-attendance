package attendance;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class AttendanceRulesTest {

    @Test
    void fiveOutOfEightNeedsFourConsecutiveClasses() {
        AttendanceStats stats = new AttendanceStats(5, 0, 3);

        assertTrue(stats.isAtRisk());
        assertEquals(62.5, stats.percentage(), 0.001);
        assertEquals(4, stats.classesToRecover());
    }

    @Test
    void exactlySeventyFivePercentIsNotAtRisk() {
        AttendanceStats stats = new AttendanceStats(3, 0, 1);

        assertFalse(stats.isAtRisk());
        assertEquals(0, stats.safeSkips());
        assertEquals(0, stats.classesToRecover());
    }

    @Test
    void fourOutOfFourAllowsOneSafeSkip() {
        AttendanceStats stats = new AttendanceStats(4, 0, 0);
        assertEquals(1, stats.safeSkips());
    }

    @Test
    void lateCountsAsAttended() {
        AttendanceStats stats = new AttendanceStats(2, 1, 1);

        assertEquals(3, stats.attended());
        assertEquals(75.0, stats.percentage(), 0.001);
        assertFalse(stats.isAtRisk());
    }

    @Test
    void emptyHistoryIsNotTreatedAsZeroPercent() {
        AttendanceStats stats = new AttendanceStats(0, 0, 0);

        assertFalse(stats.hasSessions());
        assertFalse(stats.isAtRisk());
        assertEquals("<p>No sessions yet.</p>", Reports.summary(List.of()));
    }

    @Test
    void professorCanEditOnDayThirteen() {
        LocalDate session = LocalDate.of(2026, 11, 1);
        assertFalse(SessionEditPolicy.isLocked(session, session.plusDays(13)));
    }

    @Test
    void professorCannotEditOnDayFourteen() {
        LocalDate session = LocalDate.of(2026, 11, 1);
        assertTrue(SessionEditPolicy.isLocked(session, session.plusDays(14)));
    }

    @Test
    void lockStillAppliesAfterDayFourteen() {
        LocalDate session = LocalDate.of(2026, 11, 1);
        assertTrue(SessionEditPolicy.isLocked(session, session.plusDays(30)));
    }
}
