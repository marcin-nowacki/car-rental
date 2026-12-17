package carrental;

import java.util.Objects;
import java.util.UUID;

/** A confirmed reservation of one car of a given type for a period. Immutable. */
public record Reservation(UUID id, CarType type, RentalPeriod period) {

    public Reservation {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(period, "period");
    }
}
