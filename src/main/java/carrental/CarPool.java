package carrental;

import carrental.Reservation.Status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * All cars of one type: how many there are, the reservations for them, and the lock that keeps them in step.
 *
 * <h2>When is a car free?</h2>
 * A reservation is for a type; the actual car is handed out at pickup. So a new reservation fits if, at
 * <em>every moment</em> it needs a car, fewer cars are taken than the pool has. Counting the reservations that
 * overlap the new one is NOT enough: with 2 vans, one rented Mon-Tue and one Thu-Fri, a new Tue-Thu rental
 * overlaps both, yet at no moment are more than 2 vans out. {@link #peakTaken} finds the highest number of cars
 * taken at once. If that stays below the pool size, the cars can always be handed out at pickup without moving
 * anyone (the cars needed for time intervals equal the most intervals overlapping at one moment).
 *
 * <h2>How long a reservation takes a car</h2>
 * For the time {@link Reservation#blocks} says: until the agreed end + late margin + cleaning, or, once the car
 * is back, until the real return + cleaning; a no-show or a cancelled reservation takes nothing.
 *
 * <h2>Two customers at the same time</h2>
 * "Is a car free?" and "write the reservation" must be one step, or two requests for the last car could both
 * see it free. Every method that reads or changes this pool holds its lock; the data is private, so nothing
 * outside can touch it without the lock. Pools of different types do not wait for each other.
 */
final class CarPool {

    private final CarType type;
    private final int cars;
    private final RentalRules rules;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<UUID, Reservation> reservations = new LinkedHashMap<>();

    CarPool(CarType type, int cars, RentalRules rules) {
        this.type = Objects.requireNonNull(type, "type");
        if (cars < 0) {
            throw new IllegalArgumentException("negative number of cars for " + type);
        }
        this.cars = cars;
        this.rules = Objects.requireNonNull(rules, "rules");
    }

    // ------------------------------------------------------------------ booking

    /** A new reservation for this period, or empty when no car of this type is free for all of it. */
    Optional<Reservation> tryReserve(RentalPeriod period) {
        lock.lock();
        try {
            Reservation candidate = Reservation.newReservation(type, period);
            if (peakTaken(everythingTaken(), candidate.blocks(rules).orElseThrow()) >= cars) {
                return Optional.empty();
            }
            reservations.put(candidate.id(), candidate);
            return Optional.of(candidate);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Cancels a reservation that is still waiting for pickup. False when there is no such reservation, or when it
     * can no longer be cancelled: a car that was picked up must come back, a returned car is still cleaned, and a
     * no-show stays a no-show, also before the scheduler has marked it (past the pickup deadline). A cancelled
     * reservation stays on record as CANCELLED and takes no car. A failed cancel changes nothing.
     */
    boolean cancel(UUID id, Instant now) {
        lock.lock();
        try {
            Reservation r = reservations.get(id);
            if (r == null || r.status() != Status.RESERVED || !now.isBefore(r.pickupDeadline(rules))) {
                return false;
            }
            store(r.cancelled());
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** How many cars are free for the whole of this period (0 when none). */
    int free(RentalPeriod period) {
        lock.lock();
        try {
            Reservation probe = Reservation.newReservation(type, period);
            return Math.max(0, cars - peakTaken(everythingTaken(), probe.blocks(rules).orElseThrow()));
        } finally {
            lock.unlock();
        }
    }

    Optional<Reservation> find(UUID id) {
        lock.lock();
        try {
            return Optional.ofNullable(reservations.get(id));
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ what happens later

    /**
     * The customer takes the car. Allowed from the start until the pickup deadline (see
     * {@link Reservation#pickupDeadline}), also when {@link #releaseNoShows} has not run yet; a late attempt is
     * refused but changes nothing, the scheduler marks the no-show. Not before the start: an early pickup would
     * need its own availability check.
     */
    Reservation pickUp(UUID id, Instant now) {
        lock.lock();
        try {
            Reservation r = get(id);
            if (now.isBefore(r.period().start())) {
                throw new IllegalStateException("reservation " + id + " starts at " + r.period().start());
            }
            if (r.status() == Status.RESERVED && !now.isBefore(r.pickupDeadline(rules))) {
                throw new IllegalStateException("reservation " + id + " could be picked up only until "
                        + r.pickupDeadline(rules));
            }
            return store(r.pickedUp());
        } finally {
            lock.unlock();
        }
    }

    /** The car is back now: from now + cleaning it is free again, also when that is earlier than agreed. */
    Reservation returnCar(UUID id, Instant now) {
        lock.lock();
        try {
            return store(get(id).returned(now));
        } finally {
            lock.unlock();
        }
    }

    /** Reservations not picked up by their pickup deadline lose the car; returns the ones changed now. */
    List<Reservation> releaseNoShows(Instant now) {
        lock.lock();
        try {
            List<Reservation> gone = new ArrayList<>();
            for (Reservation r : List.copyOf(reservations.values())) {
                if (r.status() == Status.RESERVED && !now.isBefore(r.pickupDeadline(rules))) {
                    gone.add(store(r.noShow()));
                }
            }
            return gone;
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ the count (caller holds the lock)

    /** The time every reservation keeps a car away (no-shows and cancelled ones keep none). */
    private List<RentalPeriod> everythingTaken() {
        List<RentalPeriod> all = new ArrayList<>();
        for (Reservation r : reservations.values()) {
            r.blocks(rules).ifPresent(all::add);
        }
        return all;
    }

    private Reservation get(UUID id) {
        Reservation r = reservations.get(id);
        if (r == null) {
            throw new NoSuchElementException("no reservation " + id);
        }
        return r;
    }

    private Reservation store(Reservation r) {
        reservations.put(r.id(), r);
        return r;
    }

    /**
     * The highest number of cars taken at the same moment within {@code window}.
     *
     * <p>Only the moments when a car is taken or comes free change the number, so only those are looked at
     * (sweep line): each period that overlaps the window gives +1 where it starts and -1 where it ends. Walking
     * these events in time order with a running total gives the number taken after each change; the largest total
     * is the answer. A period may start before the window: that is fine, because every period kept here still
     * runs at the window's start, so before it the total only goes up and never passes its value at the start.
     * At the same moment a car coming free (-1) counts before one being taken (+1), so a car free at 12:00 can
     * leave at 12:00. O(n log n) for n periods.
     */
    static int peakTaken(List<RentalPeriod> taken, RentalPeriod window) {
        record Event(Instant at, int change) {
        }
        List<Event> events = new ArrayList<>();
        for (RentalPeriod t : taken) {
            if (t.overlaps(window)) {
                events.add(new Event(t.start(), +1));
                events.add(new Event(t.end(), -1));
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
