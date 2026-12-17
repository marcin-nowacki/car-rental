package carrental;

import carrental.ReservationResult.Confirmed;
import carrental.ReservationResult.Reason;
import carrental.ReservationResult.Rejected;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One rental office: takes reservations, hands cars out and takes them back.
 *
 * <p>The office only directs each request: it turns "date, time and days" into a {@link RentalPeriod} in its
 * own time zone, takes "now" from its clock, and hands the rest to the {@link CarPool} of the type, which owns
 * the cars, the reservations and the lock (see there for how availability is decided).
 *
 * <p>Everything is kept in memory in one process; see README for how this maps to a database.
 */
public final class RentalAgency {

    private final Clock clock;
    private final ZoneId zone;
    private final Map<CarType, CarPool> pools = new EnumMap<>(CarType.class);
    private final Map<UUID, CarType> typeOf = new ConcurrentHashMap<>();

    /** With the standard rules: 1 hour cleaning, 1 hour margin for a late return, no-show after 1 hour. */
    public RentalAgency(Fleet fleet, Clock clock) {
        this(fleet, clock, RentalRules.STANDARD);
    }

    /**
     * @param clock "now", and the time zone of the office in which dates and days are meant
     * @param rules cleaning time, late-return margin and no-show limit
     */
    public RentalAgency(Fleet fleet, Clock clock, RentalRules rules) {
        Objects.requireNonNull(fleet, "fleet");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.zone = clock.getZone();
        for (CarType type : CarType.values()) {
            pools.put(type, new CarPool(type, fleet.count(type), rules));
        }
    }

    // ------------------------------------------------------------------ booking

    /**
     * Reserves one car of {@code type} from {@code start} (local time of the office) for {@code days} days.
     *
     * @throws IllegalArgumentException when {@code days} is less than 1, or {@code start} does not exist in the
     *                                  office's time zone (skipped when the clocks go forward)
     */
    public ReservationResult reserve(CarType type, LocalDateTime start, int days) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(start, "start");
        RentalPeriod period = RentalPeriod.of(start, days, zone);
        if (period.start().isBefore(clock.instant())) {
            return new Rejected(Reason.START_IN_PAST);
        }
        Optional<Reservation> made = pools.get(type).tryReserve(period);
        made.ifPresent(r -> typeOf.put(r.id(), r.type()));
        return made.<ReservationResult>map(Confirmed::new).orElseGet(() -> new Rejected(Reason.NO_CAR_AVAILABLE));
    }

    /**
     * Cancels a reservation that waits for pickup, so its car is free again for that period. The reservation stays
     * on record as CANCELLED. False when there is no such reservation, or it is already cancelled, picked up,
     * returned or a no-show (also one past its pickup deadline that the scheduler has not marked yet); then
     * nothing changes. A retry after a timeout also gets false; the caller can check {@link #find} (a real
     * system would use an idempotency key, see README).
     */
    public boolean cancel(UUID id) {
        CarType type = typeOf.get(id);
        // the pool decides under its lock, so of a cancel and a pickup at the same time only one wins
        return type != null && pools.get(type).cancel(id, clock.instant());
    }

    public Optional<Reservation> find(UUID id) {
        CarType type = typeOf.get(id);
        return type == null ? Optional.empty() : pools.get(type).find(id);
    }

    /**
     * How many cars of {@code type} are free for the whole of this rental (0 when none), counted from the
     * reservations stored right now. It does not check whether the start is in the past, and it does not promise
     * that a later {@link #reserve} succeeds: someone else may book in between. Not a history report either: it
     * shows the current state (cancelled reservations and no-shows hold no car).
     *
     * @throws IllegalArgumentException for the same invalid input as {@link #reserve}
     */
    public int available(CarType type, LocalDateTime start, int days) {
        return pools.get(type).free(RentalPeriod.of(start, days, zone));
    }

    // ------------------------------------------------------------------ pickup, return, no-show

    /**
     * The customer takes the car now.
     *
     * @throws NoSuchElementException when there is no such reservation
     * @throws IllegalStateException  before the start, after the pickup deadline, or when the reservation is not
     *                                waiting for pickup
     */
    public Reservation pickUp(UUID id) {
        return pool(id).pickUp(id, clock.instant());
    }

    /**
     * The customer brings the car back now. It is free again after cleaning, also when that is earlier than agreed.
     *
     * @throws NoSuchElementException when there is no such reservation
     * @throws IllegalStateException  when the car was not picked up
     */
    public Reservation returnCar(UUID id) {
        return pool(id).returnCar(id, clock.instant());
    }

    /**
     * Gives back the cars of customers who did not come: every reservation not picked up within the no-show limit
     * after its start. Meant to be called every few minutes by a scheduler; until then such a car simply stays
     * blocked a little longer (the safe side). Returns the reservations changed now.
     */
    public List<Reservation> releaseNoShows() {
        List<Reservation> gone = new ArrayList<>();
        pools.values().forEach(p -> gone.addAll(p.releaseNoShows(clock.instant())));
        return gone;
    }

    private CarPool pool(UUID id) {
        CarType type = typeOf.get(id);
        if (type == null) {
            throw new NoSuchElementException("no reservation " + id);
        }
        return pools.get(type);
    }
}
