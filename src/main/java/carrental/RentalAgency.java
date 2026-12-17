package carrental;

import carrental.ReservationResult.Confirmed;
import carrental.ReservationResult.Reason;
import carrental.ReservationResult.Rejected;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One rental office: takes and cancels reservations, never promising more cars of a type than it has.
 *
 * <p>The office only directs each request: it turns "date, time and days" into a {@link RentalPeriod} in its
 * own time zone, refuses a start in the past, and hands the rest to the {@link CarPool} of the asked type,
 * which owns the cars, the reservations and the lock (see there for how availability is decided).
 *
 * <p>Everything is kept in memory in one process; see README for how this maps to a database.
 */
public final class RentalAgency {

    private final Clock clock;
    private final ZoneId zone;
    private final Map<CarType, CarPool> pools = new EnumMap<>(CarType.class);
    private final Map<UUID, Reservation> byId = new ConcurrentHashMap<>();

    /** With the standard turnaround: 1 hour cleaning + 1 hour margin for a late return. */
    public RentalAgency(Fleet fleet, Clock clock) {
        this(fleet, clock, Turnaround.STANDARD);
    }

    /**
     * @param clock      "now", and the time zone of the office in which dates and days are meant
     * @param turnaround how long a car stays blocked after each agreed return time
     */
    public RentalAgency(Fleet fleet, Clock clock, Turnaround turnaround) {
        Objects.requireNonNull(fleet, "fleet");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.zone = clock.getZone();
        for (CarType type : CarType.values()) {
            pools.put(type, new CarPool(type, fleet.count(type), turnaround));
        }
    }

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
        made.ifPresent(r -> byId.put(r.id(), r));
        return made.<ReservationResult>map(Confirmed::new).orElseGet(() -> new Rejected(Reason.NO_CAR_AVAILABLE));
    }

    /** Cancels a reservation, so its car is free again for that period. False when there is no such reservation. */
    public boolean cancel(UUID id) {
        Reservation reservation = byId.remove(id);   // atomic: of two parallel cancels only one gets it
        return reservation != null && pools.get(reservation.type()).release(reservation);
    }

    public Optional<Reservation> find(UUID id) {
        return Optional.ofNullable(byId.get(id));
    }

    /** How many cars of {@code type} are still free for the whole of this period (0 when none). */
    public int available(CarType type, LocalDateTime start, int days) {
        return pools.get(type).free(RentalPeriod.of(start, days, zone));
    }
}
