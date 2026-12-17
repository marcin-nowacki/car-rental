package carrental;

import carrental.ReservationResult.Confirmed;
import carrental.ReservationResult.Reason;
import carrental.ReservationResult.Rejected;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Takes and cancels reservations for one rental office, never promising more cars of a type than it has.
 *
 * <h2>When is a car free?</h2>
 * A reservation is for a type, and the actual car is handed out at pickup. So a new reservation fits if, at
 * <em>every moment</em> of its period, fewer reservations of that type are running than there are cars.
 * Counting the existing reservations that overlap the new period is NOT enough: with 2 vans, one rented
 * Mon-Tue and one Thu-Fri, a new Tue-Thu rental overlaps both, yet at no moment are more than 2 vans out.
 * {@link #peakInUse} therefore walks through the period and finds the highest number of cars out at once.
 * If that peak stays within the fleet at every moment, the cars can always be handed out at pickup without
 * moving anyone (a known property of time intervals: the cars needed equal the most overlapping at once).
 *
 * <h2>Two customers at the same time</h2>
 * "Check if a car is free" and "write the reservation" must happen as one step, or two requests for the
 * last van could both see it free and both be confirmed. Each car type has its own lock: requests for the
 * same type wait for each other, requests for different types run in parallel.
 *
 * <h2>Cleaning and late returns</h2>
 * After each rental the car stays blocked for the {@link Turnaround} (by default 1 hour cleaning + 1 hour
 * margin for a late customer). So for the peak, a rental counts from its pickup until its return plus that time.
 *
 * <p>Everything is kept in memory in one process; see README for how this maps to a database.
 */
public final class RentalAgency {

    private final Fleet fleet;
    private final Clock clock;
    private final ZoneId zone;
    private final Duration blockedAfter;
    private final Map<CarType, ReentrantLock> locks = new EnumMap<>(CarType.class);
    private final Map<CarType, List<Reservation>> byType = new EnumMap<>(CarType.class);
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
        this.fleet = Objects.requireNonNull(fleet, "fleet");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.zone = clock.getZone();
        this.blockedAfter = Objects.requireNonNull(turnaround, "turnaround").total();
        for (CarType type : CarType.values()) {
            locks.put(type, new ReentrantLock());
            byType.put(type, new ArrayList<>());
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
        ReentrantLock lock = locks.get(type);
        lock.lock();
        try {
            List<Reservation> existing = byType.get(type);
            if (peakInUse(existing, period, blockedAfter) >= fleet.count(type)) {
                return new Rejected(Reason.NO_CAR_AVAILABLE);
            }
            var reservation = new Reservation(UUID.randomUUID(), type, period);
            existing.add(reservation);
            byId.put(reservation.id(), reservation);
            return new Confirmed(reservation);
        } finally {
            lock.unlock();
        }
    }

    /** Cancels a reservation, so its car is free again for that period. False when there is no such reservation. */
    public boolean cancel(UUID id) {
        Reservation reservation = byId.get(id);
        if (reservation == null) {
            return false;
        }
        ReentrantLock lock = locks.get(reservation.type());
        lock.lock();
        try {
            if (byId.remove(id) == null) {   // cancelled by another thread meanwhile
                return false;
            }
            byType.get(reservation.type()).remove(reservation);
            return true;
        } finally {
            lock.unlock();
        }
    }

    public Optional<Reservation> find(UUID id) {
        return Optional.ofNullable(byId.get(id));
    }

    /** How many cars of {@code type} are still free for the whole of this period (0 when none). */
    public int available(CarType type, LocalDateTime start, int days) {
        RentalPeriod period = RentalPeriod.of(start, days, zone);
        ReentrantLock lock = locks.get(type);
        lock.lock();
        try {
            return Math.max(0, fleet.count(type) - peakInUse(byType.get(type), period, blockedAfter));
        } finally {
            lock.unlock();
        }
    }

    /**
     * The highest number of cars blocked at the same moment while the new rental would need one.
     *
     * <p>A car is blocked from pickup until the agreed return plus {@code blockedAfter} (cleaning and late
     * margin); the new rental needs its car for the same stretch. Only pickups and returns change how many
     * cars are out, so only those moments are looked at (sweep line): each overlapping rental gives a +1
     * where it starts (or where the new rental starts, if earlier) and a -1 where its car is free again.
     * Walking these events in time order with a running total gives the number of cars out after each
     * change; the largest total is the answer. At the same moment a car coming free (-1) counts before a
     * pickup (+1), so a car free at 12:00 can leave at 12:00. O(n log n) for the n rentals of that type.
     */
    static int peakInUse(List<Reservation> reservations, RentalPeriod period, Duration blockedAfter) {
        record Event(Instant at, int change) {
        }
        RentalPeriod needed = new RentalPeriod(period.start(), period.end().plus(blockedAfter));
        List<Event> events = new ArrayList<>();
        for (Reservation r : reservations) {
            RentalPeriod blocked = new RentalPeriod(r.period().start(), r.period().end().plus(blockedAfter));
            if (blocked.overlaps(needed)) {
                Instant from = blocked.start().isAfter(needed.start()) ? blocked.start() : needed.start();
                events.add(new Event(from, +1));
                events.add(new Event(blocked.end(), -1));
            }
        }
        events.sort(Comparator.comparing(Event::at).thenComparingInt(Event::change));
        int running = 0;
        int peak = 0;
        for (Event e : events) {
            running += e.change();
            peak = Math.max(peak, running);
        }
        return peak;
    }
}
