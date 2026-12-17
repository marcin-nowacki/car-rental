package carrental;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * All cars of one type: how many there are, the reservations for them, and the lock that keeps the two in step.
 *
 * <h2>When is a car free?</h2>
 * A reservation is for a type, and the actual car is handed out at pickup. So a new reservation fits if, at
 * <em>every moment</em> of its period, fewer cars are out than the pool has. Counting the reservations that
 * overlap the new period is NOT enough: with 2 vans, one rented Mon-Tue and one Thu-Fri, a new Tue-Thu rental
 * overlaps both, yet at no moment are more than 2 vans out. {@link #peakInUse} finds the highest number of cars
 * out at once. If that stays within the pool at every moment, the cars can always be handed out at pickup
 * without moving anyone (the cars needed for time intervals equal the most intervals overlapping at once).
 *
 * <h2>Cleaning and late returns</h2>
 * After each rental the car stays blocked for the {@link Turnaround}, so for the peak a rental counts from its
 * pickup until its agreed return plus that time.
 *
 * <h2>Two customers at the same time</h2>
 * "Is a car free?" and "write the reservation" must be one step, or two requests for the last car could both
 * see it free. Every method that reads or changes the reservations holds this pool's lock; the list is private,
 * so nothing outside can touch it without the lock. Pools of different types do not wait for each other.
 */
final class CarPool {

    private final CarType type;
    private final int cars;
    private final Duration blockedAfter;
    private final ReentrantLock lock = new ReentrantLock();
    private final List<Reservation> reservations = new ArrayList<>();

    CarPool(CarType type, int cars, Turnaround turnaround) {
        this.type = Objects.requireNonNull(type, "type");
        if (cars < 0) {
            throw new IllegalArgumentException("negative number of cars for " + type);
        }
        this.cars = cars;
        this.blockedAfter = Objects.requireNonNull(turnaround, "turnaround").total();
    }

    /** A new reservation for this period, or empty when no car of this type is free for all of it. */
    Optional<Reservation> tryReserve(RentalPeriod period) {
        lock.lock();
        try {
            if (peakInUse(period) >= cars) {
                return Optional.empty();
            }
            var reservation = new Reservation(UUID.randomUUID(), type, period);
            reservations.add(reservation);
            return Optional.of(reservation);
        } finally {
            lock.unlock();
        }
    }

    /** Gives the car of this reservation back to the pool; false when it was not (or no longer) here. */
    boolean release(Reservation reservation) {
        lock.lock();
        try {
            return reservations.remove(reservation);
        } finally {
            lock.unlock();
        }
    }

    /** How many cars are free for the whole of this period (0 when none). */
    int free(RentalPeriod period) {
        lock.lock();
        try {
            return Math.max(0, cars - peakInUse(period));
        } finally {
            lock.unlock();
        }
    }

    /** Caller holds the lock. */
    private int peakInUse(RentalPeriod period) {
        return peakInUse(reservations, period, blockedAfter);
    }

    /**
     * The highest number of cars blocked at the same moment while the new rental would need one.
     *
     * <p>A car is blocked from pickup until the agreed return plus {@code blockedAfter}; the new rental needs
     * its car for the same stretch. Only pickups and returns change how many cars are out, so only those moments
     * are looked at (sweep line): each overlapping rental gives a +1 where it starts (or where the new rental
     * starts, if earlier) and a -1 where its car is free again. Walking these events in time order with a
     * running total gives the number of cars out after each change; the largest total is the answer. At the
     * same moment a car coming free (-1) counts before a pickup (+1), so a car free at 12:00 can leave at 12:00.
     * O(n log n) for the n rentals of the pool.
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
