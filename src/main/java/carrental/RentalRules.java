package carrental;

import java.time.Duration;
import java.util.Objects;

/**
 * The office's time rules around each rental.
 *
 * <ul>
 *   <li>{@code cleaning}: after every return the car is cleaned and checked before the next customer.</li>
 *   <li>{@code lateReturn}: a margin for a customer who brings the car back late. A car due back at 10:00 is
 *       planned to be free at 10:00 + margin + cleaning. Later than the margin, the next customer of that type
 *       must be given another car; that is handled by the staff, not by this system.</li>
 *   <li>{@code noShowAfter}: a customer who has not picked the car up this long after the start loses the
 *       reservation, and the car goes back to the pool.</li>
 * </ul>
 * Our assumption ({@link #STANDARD}): 1 hour each.
 */
public record RentalRules(Duration cleaning, Duration lateReturn, Duration noShowAfter) {

    public static final RentalRules STANDARD = new RentalRules(Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(1));
    /** No time between rentals at all; for tests of the bare boundaries. */
    public static final RentalRules NONE = new RentalRules(Duration.ZERO, Duration.ZERO, Duration.ZERO);

    public RentalRules {
        Objects.requireNonNull(cleaning, "cleaning");
        Objects.requireNonNull(lateReturn, "lateReturn");
        Objects.requireNonNull(noShowAfter, "noShowAfter");
        if (cleaning.isNegative() || lateReturn.isNegative() || noShowAfter.isNegative()) {
            throw new IllegalArgumentException("rental rule times must not be negative");
        }
    }
}
