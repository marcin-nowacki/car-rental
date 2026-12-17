# Car Rental – technical exercise

A simulated car rental office. You can reserve a car of a type (Sedan, SUV, Van) at a date and time for a
number of days, and each type has a limited number of cars. Plain Java 21, no frameworks; JUnit 5 tests.

```
mvn test
```

## Requirements and my assumptions

**Given by the exercise:** reserve a car of a given type (Sedan, SUV, Van) at a date and time for a number of
days; each type has a limited number of cars; unit tests.

**Assumed by me** (each is explained below):

- One office with roughly 20 cars and modest traffic (see *Scope and performance*).
- A reservation is for a type; the actual car is handed out at pickup (section 1).
- After each rental: 1 hour for cleaning and 1 hour margin for a late return; cleaning can differ per type
  (section 4).
- A customer who has not picked the car up 1 hour after the start is a no-show and loses the car (section 4).
- Cancel is possible only before pickup; cancelled reservations stay on record (section 4).
- "N days" means calendar days in the office's time zone (section 3).
- No customers, prices or payment (see *What I deliberately did not build*).

## What I chose to go deep on

The exercise is small, so I kept the model small. I spent the time on the places where a rental system can
quietly go wrong:

1. counting free cars correctly,
2. two customers booking the last car at the same moment,
3. time zones and clock changes,
4. the time a car really is away: cleaning, late and early returns, customers who do not come.

### 1. Free cars: count the peak, not the overlaps

A reservation is for a *type*. The actual car is handed out at pickup. So a new reservation fits when, at
every moment it needs a car, fewer cars of that type are taken than there are.

The obvious approach is to count the reservations that overlap the new one. That is wrong. Take 2 vans, one
rented 10th–12th and one 14th–16th. A rental 11th–15th overlaps both, yet at no moment are more than 2 vans out.
Counting would refuse a customer for no reason.

`CarPool.peakTaken` finds the highest number of cars taken at the same moment. The number only changes when a
car is taken or comes free, so only those moments are checked (a sweep over the start and end points, sorted by
time), not every minute.

"Peak below the number of cars" is also enough: cars handed out at pickup can always be shared so that everyone
gets one (for time intervals, the cars needed equal the most intervals that overlap at one moment).
Tests: `countingOverlapsIsNotEnoughThePeakCounts`, and `agreesWithCountingMinuteByMinuteOnRandomData`, which
compares the sweep with a slow, obviously correct count on 2,000 random cases.

### 2. No double booking when requests arrive together

"Is a car free?" and "write the reservation" happen as one step under a lock **per car type**. Requests for
the same type wait for each other; requests for different types run in parallel.

The test `neverMoreConfirmedThanCarsUnderParallelRequests` starts 64 customers for 3 SUVs, one virtual thread
each, all waiting at the same start signal, and expects exactly 3 confirmations. I checked that this test
really catches the problem: with the lock removed (and a `Thread.yield()` between check and write to make the
race likely) it confirmed 5 or 6 instead of 3. A test can only make a race likely, not prove there is none; the
real argument is that the check and the write sit under the same lock.

The same lock decides when a cancel and a pickup of one reservation arrive together: exactly one of them wins
(`cancelAndPickupAtTheSameTimeHaveExactlyOneWinner`).

### 3. Time

- Periods are **half-open** `[start, end)`: a car free again at 12:00 can leave at 12:00.
- Stored as `Instant`, so comparing two periods never depends on time zones.
- "N days" is counted in the office's time zone. One day across the spring clock change still ends at the same
  local time, even though that day has only 23 hours (and 25 in autumn).
  Tests: `oneDayAcrossTheClockChangeEndsAtTheSameLocalTime`, `oneDayAcrossTheAutumnClockChangeLasts25Hours`.
- A pickup time that does not exist (02:30 on the spring change day) throws `IllegalArgumentException`, like
  other invalid input: a booking form should not offer that time. A time that happens twice (02:30 on the
  autumn change day) means the first one. If the *end* falls into the skipped time, Java moves it forward by
  the length of the gap (in Berlin 02:30 becomes 03:30).
- "Now" comes from an injected `Clock`, so the tests give the same result every time.

### 4. When is a car really away?

Each reservation goes through these steps:

```mermaid
stateDiagram-v2
    [*] --> RESERVED : reserve
    RESERVED --> PICKED_UP : pickUp (not before the start)
    RESERVED --> NO_SHOW : not picked up 1 h after the start
    RESERVED --> CANCELLED : cancel (before the pickup limit)
    PICKED_UP --> RETURNED : returnCar
```

How long a reservation keeps a car away from other customers (`Reservation.blocks`):

| Step | The car is away until |
|---|---|
| RESERVED, PICKED_UP | agreed return + 1 h margin for lateness + 1 h cleaning |
| RETURNED | real return + 1 h cleaning (an early return frees the car early; no lateness margin is needed, the car is here) |
| NO_SHOW, CANCELLED | not at all: the car goes back to the pool (the reservation stays on record) |

Rules between the steps:

- **Cancel** works only while the reservation waits for pickup (RESERVED) and its pickup time has not passed.
  A picked-up car must come back, a returned car is still cleaned, a no-show stays a no-show. A cancelled
  reservation is kept as CANCELLED, not deleted, so the history stays complete. A failed cancel changes nothing.
- **Pickup** works from the start until 1 hour after it (the no-show limit), and never at or after the agreed
  end. `pickUp` checks this itself, so it does not depend on the scheduler having run. A late attempt is refused
  without changing anything; `releaseNoShows()` marks the no-show.

**Request timing.** For booking, pickup and cancellation, the agency records the request time before waiting
for the pool lock. That timestamp determines whether the request met the deadline. The pool checks the current
reservation state under the lock, so a cancellation or no-show already recorded still takes effect.

The three times are `RentalRules` (assumption: **1 hour each**) and can be set per office. Cleaning can also
differ per car type, for example a van that takes longer:
`RentalRules.STANDARD.withCleaning(CarType.VAN, Duration.ofHours(2))`. Types without their own value use the
default.
A customer more than 1 hour late means the next customer needs another car. That is a job for the staff
(another car, an upgrade, a phone call), not something this system can prevent.

Tests: `RentalLifecycleTest`.

### 5. Structure

```mermaid
classDiagram
    direction LR
    class RentalAgency {
        +reserve(type, start, days) ReservationResult
        +cancel(id) boolean
        +pickUp(id) Reservation
        +returnCar(id) Reservation
        +releaseNoShows() List~Reservation~
        +available(type, start, days) int
    }
    class CarPool {
        -int cars
        -lock
        -reservations
        ~tryReserve(period)
        ~peakTaken(taken, window)$ int
    }
    class Reservation {
        <<record>>
        id, type, period, status, returnedAt
        ~blocks(rules) Optional~RentalPeriod~
    }
    class RentalPeriod {
        <<record>>
        start, end
    }
    class RentalRules {
        <<record>>
        cleaning, lateReturn, noShowAfter, cleaningByType
        +withCleaning(type, time) RentalRules
        +cleaningFor(type) Duration
    }
    class ReservationResult {
        <<sealed>>
        Confirmed or Rejected
    }
    RentalAgency "1" *-- "3" CarPool : one per CarType
    CarPool "1" o-- "*" Reservation
    CarPool --> RentalRules
    Reservation --> RentalPeriod
    RentalAgency ..> ReservationResult
```

- `RentalAgency` only directs requests: it turns "date, time, days" into a period in the office's time zone,
  takes "now" from the clock, and passes the rest to the `CarPool` of that type.
- A `CarPool` owns everything about one car type: the number of cars, the reservations, the
  lock and the count. Its data is private, so nothing can read or change it without the lock.
- `Reservation` is immutable. A step (pickup, return, no-show, cancel) creates a new one, and only the allowed steps
  exist: returning a car that was never picked up throws.

### Smaller decisions

- "No car free" is a **value** (`ReservationResult`, a sealed interface), not an exception. It is a normal
  business answer. A sealed result type lets the compiler check that a switch expression covers every
  permitted outcome without a default branch. Wrong input (0 days, null) or a wrong
  step (pickup twice) throws, because that is a bug in the caller.
- No-shows are released by `releaseNoShows()`, meant to run every few minutes from a scheduler. Until it runs,
  such a car stays blocked a little longer: the safe side. If the scheduler stopped, these cars would stay
  blocked for good, so in production it needs monitoring (time of the last run).

## What I deliberately did not build

Each of these is real, but would add breadth rather than depth. How I would do them:

- **Extending a rental while driving:** check only the extra days, without counting the customer's own reservation.
- **Late more than the margin:** list the next reservations at risk, so the staff can find another car.
- **A car that breaks:** take one car out of the count from now until it is repaired (with no end while
  nobody knows it). For the count this is the same as a rental: "one car not available from X to Y". The
  answer would list the reservations that no longer fit, so the staff can call those customers; customers
  who already drive a car are never touched. Pickup would then also have to check that a working car is
  really there.
- **Changing dates:** reserve the new period first, cancel the old one only if that worked, in one locked step,
  so the customer never loses the old slot.
- **Upgrade when a type is full** (no sedan, but an SUV for the same price): try the next type up.
- **The same request sent twice** (double click, network retry): an idempotency key per request.
- **Limits:** how far ahead and how long a rental may be.
- **Picking a specific car** (licence plate): then the peak rule is no longer enough, and cars would have to be
  assigned at booking time.
- **Several branches.** Assumed here: one location. More branches without one-way rentals work with today's
  design: one `RentalAgency` per branch, each with its own pools and locks. The real change is a one-way rental
  (pick up in A, return in B): the car then moves from A's pool to B's, so B's free cars depend on returns
  from other branches, and the staff may move cars between branches.
- Customers, prices, payment.

## Scope and performance

I assumed a single rental office with roughly 20 cars and modest request volume. I prioritized correctness
and readability. Availability checks reuse the same booking rules as reservations, at the cost of creating a
temporary reservation and generating a UUID. I haven't benchmarked this implementation.

Even a small fleet can accumulate a long booking history: today every check scans all reservations of the type,
so its cost grows with history, not with the number of cars. For a larger workload, in this order:

1. **Measure first:** response times, the number of reservations scanned per request and time spent waiting
   for each pool lock.
2. **If historical scans dominated:** move finished reservations (returned and cleaned, no-shows, cancelled,
   past) out of the pool into an archive, so a check only scans current and future bookings.
3. **At a real scale:** reservations in a database with an index on the blocked period, so the database returns
   only the bookings that overlap the requested window. No hand-written interval tree.

## Known limitations

- **One process, in memory.** The lock only protects one JVM, and data is lost on restart.
- **Pickup does not check that a car is physically there.** The count guarantees a car when everyone keeps
  to the margin. If a customer is more than 1 hour late, the next one still "picks up"; finding another car
  is the staff's job (see above).
- **Lock per type** handles all bookings of one type one after another. Fine for one office; a busy system
  would lock per type *and* location, or let the database decide (below).
- **The count reads all of a type's reservations** (O(n log n)); old ones are never removed (see above).

## How this would look in production

- **The database decides.** One row per reservation. To prevent overbooking across many servers, every
  operation that changes free cars (reserve, cancel, pickup, return, no-show) first locks the row of that fleet
  type (`SELECT … FOR UPDATE`). Inside the same transaction it loads the overlapping reservations, runs
  the same peak check, and writes only if a car is free. A counter per day and type would not work here: rentals
  start at any hour, so a car back at 08:00 can leave again at 14:00 on the same day. (A PostgreSQL exclusion
  constraint works directly only when reserving a specific car.)
- **Idempotency key** on every request, so a retry after a timeout does not book twice.
- **Audit trail:** every step (reserved, refused, cancelled, picked up, returned, no-show) is written as
  an event in the same transaction (transactional outbox) and sent on to billing and fleet services.
- **Monitoring:** refusals by reason, no-shows, time spent waiting for the lock; a trace id on
  every request.

## Use of AI

I used Claude as a pair programmer for the code and tests. I set the requirements, reviewed every decision,
and added the rules for cleaning, late and early returns and no-shows.
