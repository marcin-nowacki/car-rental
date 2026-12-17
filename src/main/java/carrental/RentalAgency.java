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
 * One rental office: takes reservations, hands cars out and takes them back, and reacts to cars that break.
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
     * @throws IllegalArgumentException when {@code days} is less than 1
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

    /** Cancels a reservation, so its car is free again for that period. False when there is no such reservation. */
    public boolean cancel(UUID id) {
        CarType type = typeOf.remove(id);   // atomic: of two parallel cancels only one gets it
        return type != null && pools.get(type).release(id);
    }

    public Optional<Reservation> find(UUID id) {
        CarType type = typeOf.get(id);
        return type == null ? Optional.empty() : pools.get(type).find(id);
    }

    /** How many cars of {@code type} are still free for the whole of this rental (0 when none). */
    public int available(CarType type, LocalDateTime start, int days) {
        return pools.get(type).free(RentalPeriod.of(start, days, zone));
    }

    // ------------------------------------------------------------------ pickup, return, no-show

    /**
     * The customer takes the car now.
     *
     * @throws NoSuchElementException when there is no such reservation
     * @throws IllegalStateException  before the start, or when the reservation is not waiting for pickup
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

    // ------------------------------------------------------------------ cars that break

    /**
     * One car of {@code type} is out of service from now until {@link #carRepaired}. The answer lists the
     * reservations that no longer fit, so the staff can call those customers.
     */
    public Breakdown carOutOfService(CarType type) {
        return pools.get(Objects.requireNonNull(type, "type")).outOfService(clock.instant());
    }

    /** The car of this breakdown is back in service from now. False when there is no such open breakdown. */
    public boolean carRepaired(Breakdown breakdown) {
        return pools.get(breakdown.type()).repaired(breakdown.id(), clock.instant());
    }

    private CarPool pool(UUID id) {
        CarType type = typeOf.get(id);
        if (type == null) {
            throw new NoSuchElementException("no reservation " + id);
        }
        return pools.get(type);
    }
}
