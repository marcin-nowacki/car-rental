package carrental;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * The time a car is away: from {@code start} (inclusive) to {@code end} (exclusive).
 *
 * <p>Half-open, so a car returned at 10:00 can leave again at 10:00: back-to-back rentals do not overlap.
 *
 * <p>Stored as {@link Instant}s (points on the global timeline), so comparisons never depend on time zones.
 * The length in days is applied in the rental office's zone, so "1 day" from 10:00 ends at 10:00 the next
 * calendar day, even when the clocks change in between (that day then has 23 or 25 hours).
 */
public record RentalPeriod(Instant start, Instant end) {

    public RentalPeriod {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        if (!end.isAfter(start)) {
            throw new IllegalArgumentException("end must be after start");
        }
    }

    /** {@code days} calendar days from {@code start}, as local time in {@code zone}. */
    public static RentalPeriod of(LocalDateTime start, int days, ZoneId zone) {
        if (days < 1) {
            throw new IllegalArgumentException("days must be at least 1, was " + days);
        }
        var from = start.atZone(zone);
        return new RentalPeriod(from.toInstant(), from.plusDays(days).toInstant());
    }

    public boolean overlaps(RentalPeriod other) {
        return start.isBefore(other.end) && other.start.isBefore(end);
    }
}
