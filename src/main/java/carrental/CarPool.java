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
 * All cars of one type: how many there are, the reservations for them, cars out of service, and the lock that
 * keeps them in step.
 *
 * <h2>When is a car free?</h2>
 * A reservation is for a type; the actual car is handed out at pickup. So a new reservation fits if, at
 * <em>every moment</em> it needs a car, fewer cars are taken than the pool has. Counting the reservations that
 * overlap the new one is NOT enough: with 2 vans, one rented Mon-Tue and one Thu-Fri, a new Tue-Thu rental
 * overlaps both, yet at no moment are more than 2 vans out. {@link #peakTaken} finds the highest number of cars
 * taken at once. If that stays below the pool size, the cars can always be handed out at pickup without moving
 * anyone (the cars needed for time intervals equal the most intervals overlapping at one moment).
 *
 * <h2>What takes a car</h2>
 * A reservation, for the time {@link Reservation#blocks} says: until the agreed end + late margin + cleaning,
 * or, once the car is back, until the real return + cleaning; a no-show takes nothing. A car out of service
 * takes one car from when it broke until it is repaired (open-ended while nobody knows). Both are the same kind
 * of thing for the count: "one car not available from X to Y".
 *
 * <h2>Two customers at the same time</h2>
 * "Is a car free?" and "write the reservation" must be one step, or two requests for the last car could both
 * see it free. Every method that reads or changes this pool holds its lock; the data is private, so nothing
 * outside can touch it without the lock. Pools of different types do not wait for each other.
 */
final class CarPool {

    /** A car out of service from {@code from}; {@code until} is null while nobody knows when it is repaired. */
    private record Outage(UUID id, Instant from, Instant until) {
    }

    /** "One car not available from {@code from} to {@code until}" (null: no end known). */
    private record Taken(Instant from, Instant until) {
    }

    private final CarType type;
    private final int cars;
    private final RentalRules rules;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<UUID, Reservation> reservations = new LinkedHashMap<>();
    private final Map<UUID, Outage> outages = new LinkedHashMap<>();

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
            if (!fits(candidate, everythingTaken())) {
                return Optional.empty();
            }
            reservations.put(candidate.id(), candidate);
            return Optional.of(candidate);
        } finally {
            lock.unlock();
        }
    }

    /** Removes a reservation; false when it was not (or no longer) here. */
    boolean release(UUID id) {
        lock.lock();
        try {
            return reservations.remove(id) != null;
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

    /** The customer takes the car. Not before the start: an early pickup would need its own availability check. */
    Reservation pickUp(UUID id, Instant now) {
        lock.lock();
        try {
            Reservation r = get(id);
            if (now.isBefore(r.period().start())) {
                throw new IllegalStateException("reservation " + id + " starts at " + r.period().start());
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

    /** Reservations not picked up {@code noShowAfter} after their start lose the car; the ones changed now. */
    List<Reservation> releaseNoShows(Instant now) {
        lock.lock();
        try {
            List<Reservation> gone = new ArrayList<>();
            for (Reservation r : List.copyOf(reservations.values())) {
                if (r.status() == Status.RESERVED && !now.isBefore(r.period().start().plus(rules.noShowAfter()))) {
                    gone.add(store(r.noShow()));
                }
            }
            return gone;
        } finally {
            lock.unlock();
        }
    }

    /**
     * One car is out of service from now, until {@link #repaired}. Returns the reservations that no longer fit.
     *
     * <p>Who keeps a car: reservations whose customer already has a car are never touched. The rest are given
     * their car again in pickup order (first come, first served); those that no longer fit are "affected".
     * Trade-off: this keeps the earliest pickups, not the largest number of customers. Keeping the most would
     * hand out cars in order of return time instead (the classic greedy for interval scheduling).
     */
    Breakdown outOfService(Instant now) {
        lock.lock();
        try {
            var outage = new Outage(UUID.randomUUID(), now, null);
            outages.put(outage.id(), outage);
            return new Breakdown(outage.id(), type, noLongerFitting(now));
        } finally {
            lock.unlock();
        }
    }

    /** The car is back in service from now. False when there is no such open outage. */
    boolean repaired(UUID outageId, Instant now) {
        lock.lock();
        try {
            Outage o = outages.get(outageId);
            if (o == null || o.until() != null) {
                return false;
            }
            outages.put(outageId, new Outage(o.id(), o.from(), now.isAfter(o.from()) ? now : o.from()));
            return true;
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ the count (caller holds the lock)

    private List<Reservation> noLongerFitting(Instant now) {
        List<Taken> kept = new ArrayList<>();
        outages.values().forEach(o -> kept.add(new Taken(o.from(), o.until())));
        List<Reservation> waiting = new ArrayList<>();
        for (Reservation r : reservations.values()) {
            Optional<RentalPeriod> b = r.blocks(rules);
            if (b.isEmpty() || !b.get().end().isAfter(now)) {
                continue;   // no-shows and rentals already over do not matter
            }
            if (r.status() == Status.RESERVED) {
                waiting.add(r);
            } else {
                kept.add(new Taken(b.get().start(), b.get().end()));   // the customer has a car already
            }
        }
        waiting.sort(Comparator.comparing(r -> r.period().start()));
        List<Reservation> affected = new ArrayList<>();
        for (Reservation r : waiting) {
            if (fits(r, kept)) {
                RentalPeriod b = r.blocks(rules).orElseThrow();
                kept.add(new Taken(b.start(), b.end()));
            } else {
                affected.add(r);
            }
        }
        return affected;
    }

    private boolean fits(Reservation r, List<Taken> taken) {
        return peakTaken(taken, r.blocks(rules).orElseThrow()) < cars;
    }

    /** Everything that takes a car: all outages and all reservations. */
    private List<Taken> everythingTaken() {
        List<Taken> all = new ArrayList<>();
        outages.values().forEach(o -> all.add(new Taken(o.from(), o.until())));
        for (Reservation r : reservations.values()) {
            r.blocks(rules).ifPresent(b -> all.add(new Taken(b.start(), b.end())));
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
     * (sweep line): each {@link Taken} that overlaps the window gives +1 where it starts (or where the window
     * starts, if earlier) and -1 where it ends (none while its end is unknown). Walking these events in time order
     * with a running total gives the number taken after each change; the largest total is the answer. At the same
     * moment a car coming free (-1) counts before one being taken (+1), so a car free at 12:00 can leave at 12:00.
     * O(n log n) for n entries.
     */
    static int peakTaken(List<Taken> taken, RentalPeriod window) {
        record Event(Instant at, int change) {
        }
        List<Event> events = new ArrayList<>();
        for (Taken t : taken) {
            boolean overlaps = t.from().isBefore(window.end()) && (t.until() == null || t.until().isAfter(window.start()));
            if (overlaps) {
                events.add(new Event(t.from().isAfter(window.start()) ? t.from() : window.start(), +1));
                if (t.until() != null) {
                    events.add(new Event(t.until(), -1));
                }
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

    /** For tests of the count alone: reservations as plain periods, nothing after them. */
    static int peakInUse(List<Reservation> list, RentalPeriod window) {
        List<Taken> taken = new ArrayList<>();
        list.forEach(r -> taken.add(new Taken(r.period().start(), r.period().end())));
        return peakTaken(taken, window);
    }
}
