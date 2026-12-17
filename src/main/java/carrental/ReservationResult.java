package carrental;

/**
 * The answer to a reservation request. A "no" is a normal business outcome, not an error, so it is a value
 * the caller must handle (the sealed interface makes a {@code switch} over it exhaustive), not an exception.
 * Wrong input (null, zero days) still throws, because that is a programming error of the caller.
 */
public sealed interface ReservationResult {

    record Confirmed(Reservation reservation) implements ReservationResult {
    }

    record Rejected(Reason reason) implements ReservationResult {
    }

    enum Reason {
        /** All cars of the type are taken at some moment of the period. */
        NO_CAR_AVAILABLE,
        /** The period starts before now. */
        START_IN_PAST
    }
}
