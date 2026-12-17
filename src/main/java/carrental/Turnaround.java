package carrental;

import java.time.Duration;
import java.util.Objects;

/**
 * How long a car stays blocked after the agreed return time, before the next customer can take it.
 *
 * <p>Two parts: time to clean and check the car, and a margin for a customer who brings it back late.
 * Our assumption ({@link #STANDARD}): 1 hour cleaning + 1 hour margin. A customer up to 1 hour late causes no
 * problem; later than that, the next customer of that type must get another car (handled by the staff,
 * not by this system).
 */
public record Turnaround(Duration cleaning, Duration lateReturn) {

    public static final Turnaround STANDARD = new Turnaround(Duration.ofHours(1), Duration.ofHours(1));
    public static final Turnaround NONE = new Turnaround(Duration.ZERO, Duration.ZERO);

    public Turnaround {
        Objects.requireNonNull(cleaning, "cleaning");
        Objects.requireNonNull(lateReturn, "lateReturn");
        if (cleaning.isNegative() || lateReturn.isNegative()) {
            throw new IllegalArgumentException("turnaround times must not be negative");
        }
    }

    public Duration total() {
        return cleaning.plus(lateReturn);
    }
}
