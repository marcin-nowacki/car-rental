# Car Rental – technical exercise

A simulated car rental office. You can reserve a car of a type (Sedan, SUV, Van) at a date and time for a
number of days, and each type has a limited number of cars. Plain Java 21, no frameworks; JUnit 5 tests.

```
mvn test
```

## What I chose to go deep on

The exercise is small, so I kept the model small. I spent the time on the places where a rental system can
quietly go wrong:

1. counting free cars correctly,
2. two customers booking the last car at the same moment,
3. time zones and clock changes,
4. the time a car really is away: cleaning, late and early returns, customers who do not come, cars that break.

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
Test: `countingOverlapsIsNotEnoughThePeakCounts`.

### 2. No double booking when requests arrive together

"Is a car free?" and "write the reservation" happen as one step under a lock **per car type**. Requests for
the same type wait for each other; requests for different types run in parallel.

The test `neverMoreConfirmedThanCarsUnderParallelRequests` sends 64 requests at once for 3 SUVs and expects
exactly 3 confirmations. I checked that this test really catches the problem: with the lock removed (and a
`Thread.yield()` between check and write to make the race likely) it confirmed 16 instead of 3.

### 3. Time

- Periods are **half-open** `[start, end)`: a car free again at 12:00 can leave at 12:00.
- Stored as `Instant`, so comparing two periods never depends on time zones.
- "N days" is counted in the office's time zone. One day across the spring clock change still ends at the same
  local time, even though that day has only 23 hours. Test: `oneDayAcrossTheClockChangeEndsAtTheSameLocalTime`.
- "Now" comes from an injected `Clock`, so the tests give the same result every time.

### 4. When is a car really away?

Each reservation goes through these steps:

```mermaid
stateDiagram-v2
    [*] --> RESERVED : reserve
    RESERVED --> PICKED_UP : pickUp (not before the start)
    RESERVED --> NO_SHOW : not picked up 1 h after the start
    RESERVED --> [*] : cancel
    PICKED_UP --> RETURNED : returnCar
```

How long a reservation keeps a car away from other customers (`Reservation.blocks`):

| Step | The car is away until |
|---|---|
| RESERVED, PICKED_UP | agreed return + 1 h margin for lateness + 1 h cleaning |
| RETURNED | real return + 1 h cleaning (an early return frees the car early; no lateness margin is needed, the car is here) |
| NO_SHOW | not at all: the car goes back to the pool |

The three times are `RentalRules` (assumption: **1 hour each**) and can be set per office. Cleaning can also
differ per car type, for example a van that takes longer:
`RentalRules.STANDARD.withCleaning(CarType.VAN, Duration.ofHours(2))`. Types without their own value use the
default.
A customer more than 1 hour late means the next customer needs another car. That is a job for the staff
(another car, an upgrade, a phone call), not something this system can prevent.

**A car that breaks.** `carOutOfService(type)` takes one car out from now until `carRepaired`, with no end
date while nobody knows it. For the count this is the same kind of thing as a rental: "one car not available
from X to Y". The answer lists the reservations that no longer fit, so the staff can call those customers.
Nothing is cancelled automatically; people decide.

Who keeps a car after a breakdown: a customer who already drives a car is never touched. The others keep
their car in pickup order (first come, first served). Trade-off: this keeps the earliest pickups, not the most
customers. Keeping the most customers would hand out cars in order of return time instead.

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
        +carOutOfService(type) Breakdown
        +carRepaired(breakdown) boolean
        +available(type, start, days) int
    }
    class CarPool {
        -int cars
        -lock
        -reservations
        -outages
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
    class Breakdown {
        <<record>>
        id, type, affected
    }
    RentalAgency "1" *-- "3" CarPool : one per CarType
    CarPool "1" o-- "*" Reservation
    CarPool --> RentalRules
    Reservation --> RentalPeriod
    RentalAgency ..> ReservationResult
    RentalAgency ..> Breakdown
```

- `RentalAgency` only directs requests: it turns "date, time, days" into a period in the office's time zone,
  takes "now" from the clock, and passes the rest to the `CarPool` of that type.
- A `CarPool` owns everything about one car type: the number of cars, the reservations, the broken cars, the
  lock and the count. Its data is private, so nothing can read or change it without the lock.
- `Reservation` is immutable. A step (pickup, return, no-show) creates a new one, and only the allowed steps
  exist: returning a car that was never picked up throws.

### Smaller decisions

- "No car free" is a **value** (`ReservationResult`, a sealed interface), not an exception. It is a normal
  business answer, and the compiler makes the caller handle both cases. Wrong input (0 days, null) or a wrong
  step (pickup twice) throws, because that is a bug in the caller.
- No-shows are released by `releaseNoShows()`, meant to run every few minutes from a scheduler. Until it runs,
  such a car stays blocked a little longer: the safe side.

## What I deliberately did not build

Each of these is real, but would add breadth rather than depth. How I would do them:

- **Extending a rental while driving:** check only the extra days, without counting the customer's own reservation.
- **Late more than the margin:** list the next reservations at risk, like after a breakdown.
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

## Known limitations

- **One process, in memory.** The lock only protects one JVM, and data is lost on restart.
- **Lock per type** handles all bookings of one type one after another. Fine for one office; a busy system
  would lock per type *and* location, or let the database decide (below).
- **The count reads all of a type's reservations** (O(n log n)). Old reservations are never removed; a real
  system would only load the ones that overlap the asked period (an index on start and end).

## How this would look in production

- **The database decides.** One row per reservation. To prevent overbooking across many servers: lock the
  type's row (`SELECT … FOR UPDATE`) and run the same peak check inside the transaction, or keep one row per
  day and type with a `CHECK (taken <= cars)` constraint. (A PostgreSQL exclusion constraint works directly
  only when reserving a specific car.)
- **Idempotency key** on every request, so a retry after a timeout does not book twice.
- **Audit trail:** every step (reserved, refused, picked up, returned, no-show, broken, repaired) is written as
  an event in the same transaction (transactional outbox) and sent on to billing and fleet services.
- **Monitoring:** refusals by reason, no-shows, breakdowns, time spent waiting for the lock; a trace id on
  every request.

## Use of AI

I used Claude as a pair programmer for the code and tests. I set the requirements, reviewed every decision,
and added the rules for cleaning, late and early returns, no-shows and broken cars.
