package carrental;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A reservation of one car of a type for a period, and how far it has got.
 *
 * <p>Immutable: a step (pickup, return, no-show, cancel) gives a new {@code Reservation}, and only the allowed
 * steps exist: RESERVED -> PICKED_UP -> RETURNED, or RESERVED -> NO_SHOW, or RESERVED -> CANCELLED. A wrong
 * step (returning a car that was never picked up) is a bug in the caller and throws.
 */
public record Reservation(UUID id, CarType type, RentalPeriod period, Status status, Instant returnedAt) {

    public enum Status {
        /** Booked, car not picked up yet. */
        RESERVED,
        /** The customer has the car. */
        PICKED_UP,
        /** The car is back; {@link #returnedAt()} says when. */
        RETURNED,
        /** Not picked up in time; the car went back to the pool. */
        NO_SHOW,
        /** Cancelled before pickup; kept on record, the car went back to the pool. */
        CANCELLED
    }

    public Reservation {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(period, "period");
        Objects.requireNonNull(status, "status");
        if ((status == Status.RETURNED) != (returnedAt != null)) {
            throw new IllegalArgumentException("returnedAt is set exactly when the car is returned");
        }
    }

    static Reservation newReservation(CarType type, RentalPeriod period) {
        return new Reservation(UUID.randomUUID(), type, period, Status.RESERVED, null);
    }

    Reservation pickedUp() {
        require(Status.RESERVED, "pick up");
        return new Reservation(id, type, period, Status.PICKED_UP, null);
    }

    Reservation returned(Instant at) {
        require(Status.PICKED_UP, "return");
        return new Reservation(id, type, period, Status.RETURNED, at);
    }

    Reservation cancelled() {
        require(Status.RESERVED, "cancel");
        return new Reservation(id, type, period, Status.CANCELLED, null);
    }

    Reservation noShow() {
        require(Status.RESERVED, "mark as no-show");
        return new Reservation(id, type, period, Status.NO_SHOW, null);
    }

    /**
     * Until when (exclusive) the car can be picked up: {@code noShowAfter} after the start, but never at or after
     * the agreed end. The same moment makes a waiting reservation a no-show.
     */
    Instant pickupDeadline(RentalRules rules) {
        Instant limit = period.start().plus(rules.noShowAfter());
        return limit.isBefore(period.end()) ? limit : period.end();
    }

    /**
     * The time this reservation keeps a car away from other customers, or empty when it keeps none (no-show,
     * cancelled).
     *
     * <ul>
     *   <li>Not back yet: from the start until the agreed end + late margin + cleaning.</li>
     *   <li>Back: until the real return + cleaning. An early return frees the car early, and needs no late
     *       margin any more, because the car is already here.</li>
     * </ul>
     */
    Optional<RentalPeriod> blocks(RentalRules rules) {
        return switch (status) {
            case RESERVED, PICKED_UP -> Optional.of(new RentalPeriod(period.start(),
                    period.end().plus(rules.lateReturn()).plus(rules.cleaningFor(type))));
            case RETURNED -> {
                Instant free = returnedAt.plus(rules.cleaningFor(type));
                yield free.isAfter(period.start())
                        ? Optional.of(new RentalPeriod(period.start(), free))
                        : Optional.empty();
            }
            case NO_SHOW, CANCELLED -> Optional.empty();
        };
    }

    private void require(Status expected, String step) {
        if (status != expected) {
            throw new IllegalStateException("cannot " + step + " reservation " + id + ": it is " + status);
        }
    }
}
