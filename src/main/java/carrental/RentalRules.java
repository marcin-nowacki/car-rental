package carrental;

import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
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
 *       reservation, and the car goes back to the pool. Must be more than zero: a customer needs some time
 *       to arrive. Pickup is never possible after the agreed end, however long this is.</li>
 * </ul>
 * Our assumption ({@link #STANDARD}): 1 hour each.
 *
 * <p>Cleaning can differ per car type (a van may take longer): {@code STANDARD.withCleaning(CarType.VAN,
 * Duration.ofHours(2))}. Types without their own value use the default {@code cleaning}.
 */
public record RentalRules(Duration cleaning, Duration lateReturn, Duration noShowAfter,
                          Map<CarType, Duration> cleaningByType) {

    public static final RentalRules STANDARD =
            new RentalRules(Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(1));
    /** No cleaning and no late margin, so rentals can follow back to back; the 1 hour pickup limit stays. */
    public static final RentalRules NO_BUFFER = new RentalRules(Duration.ZERO, Duration.ZERO, Duration.ofHours(1));

    /** The same cleaning time for every type. */
    public RentalRules(Duration cleaning, Duration lateReturn, Duration noShowAfter) {
        this(cleaning, lateReturn, noShowAfter, Map.of());
    }

    public RentalRules {
        Objects.requireNonNull(cleaning, "cleaning");
        Objects.requireNonNull(lateReturn, "lateReturn");
        Objects.requireNonNull(noShowAfter, "noShowAfter");
        Objects.requireNonNull(cleaningByType, "cleaningByType");
        if (cleaning.isNegative() || lateReturn.isNegative() || noShowAfter.isNegative()
                || cleaningByType.values().stream().anyMatch(Duration::isNegative)) {
            throw new IllegalArgumentException("rental rule times must not be negative");
        }
        if (noShowAfter.isZero()) {
            throw new IllegalArgumentException("noShowAfter must be more than zero, or nobody could pick a car up");
        }
        cleaningByType = cleaningByType.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new EnumMap<>(cleaningByType));
    }

    /** The same rules, but this car type takes {@code time} to clean. */
    public RentalRules withCleaning(CarType type, Duration time) {
        var byType = new EnumMap<CarType, Duration>(CarType.class);
        byType.putAll(cleaningByType);
        byType.put(Objects.requireNonNull(type, "type"), Objects.requireNonNull(time, "time"));
        return new RentalRules(cleaning, lateReturn, noShowAfter, byType);
    }

    /** How long a car of this type is cleaned after each return. */
    public Duration cleaningFor(CarType type) {
        return cleaningByType.getOrDefault(type, cleaning);
    }
}
