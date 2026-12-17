# Car Rental – technical exercise

A simulated car rental office: reserve a car of a type (Sedan, SUV, Van) at a date and time for a number of days,
with a limited number of cars per type. Plain Java 21, no frameworks; JUnit 5 tests.

```
mvn test
```

## What I chose to go deep on

The exercise is small, so I kept the model small and spent the time on the three places where a rental system
can quietly go wrong: **counting availability correctly**, **two customers booking at the same moment**,
**time**, and **cars that come back late**.

### 1. Availability is a peak, not a count

A reservation is for a *type*; the actual car is handed out at pickup. A new reservation therefore fits when,
at every moment of its period, fewer reservations of that type are running than there are cars.

Counting the reservations that overlap the new period is the obvious approach, and it is wrong. With 2 vans,
one rented 10th–12th and one 14th–16th, a rental 11th–15th overlaps both, yet at no moment are more than
2 vans out. `CarPool.peakInUse` finds the highest number of cars out at once and accepts the request only if that
peak is below the fleet size. The number of cars out only changes at a pickup or a return, so only those moments
are checked (a sweep line over the start and end points, sorted by time), not every minute.

Because cars are assigned at pickup, "peak ≤ cars" is also *sufficient*: overlapping time intervals can always
be shared out among as many cars as the most intervals that overlap at one moment (interval graphs are perfect;
greedy assignment by start time achieves it). Test: `countingOverlapsIsNotEnoughThePeakCounts`.

### 2. No double booking under concurrency

"Is a car free?" and "write the reservation" happen as one step under a lock **per car type**: requests for
the same type wait for each other, requests for different types run in parallel. The test
`neverMoreConfirmedThanCarsUnderParallelRequests` fires 64 simultaneous requests at 3 SUVs and expects exactly 3
confirmations. I checked that this test really catches the race: with the lock removed (and a `Thread.yield()` between check and write to widen the window) it confirmed 16 instead of 3.

### 3. Time

- Periods are **half-open** `[start, end)`: when a car is free again at 12:00, it can leave at 12:00.
- Stored as `Instant`, so comparisons never depend on time zones.
- "N days" is applied in the office's zone: one day across the spring clock change ends at the same local time
  (that day has 23 hours). Test: `oneDayAcrossTheClockChangeEndsAtTheSameLocalTime`.
- "Now" comes from an injected `Clock`, so the tests are repeatable.

### 4. Cleaning and late returns

A car returned at 10:00 cannot go straight to the next customer at 10:00: it has to be cleaned, and the
customer may be late. After each agreed return the car stays blocked for a `Turnaround`.
**Assumption: 1 hour cleaning + 1 hour margin for a late return**, so a car returned at 10:00 is free at 12:00.
Both values can be set per office (`new RentalAgency(fleet, clock, turnaround)`).
If a customer is more than 1 hour late, the next customer of that type must be given another car; that is a
job for the staff (another car, an upgrade, a phone call), not something this system can prevent.
Tests: the `Turnarounds` group.

### 5. Structure

`RentalAgency` only directs requests: it turns "date, time, days" into a period in the office's time zone,
refuses a start in the past, and hands the rest to the `CarPool` of that type. A `CarPool` owns everything about
one car type: the number of cars, its reservations, its lock and the peak calculation. The reservations are
private to the pool, so nothing can read or change them without the lock.

### Smaller decisions

- A refusal (`NO_CAR_AVAILABLE`, `START_IN_PAST`) is a **value** (`ReservationResult`, a sealed interface), not
  an exception: it is a normal business outcome and the compiler makes the caller handle both cases.
  Wrong input (0 days, null) throws, because that is a bug in the caller.
- Domain types are immutable records; the fleet is fixed at construction.

## Known limitations and trade-offs

- **One process, in memory.** The lock only protects one JVM; data is lost on restart.
- **Per-type lock** serialises all bookings of one type. Fine for one office; a busy system would lock per
  type *and* location, or let the database decide (below).
- **O(n log n) per request** over that type's reservations. Past reservations are never removed; a real system
  would only load reservations overlapping the asked period (an index on start/end, or an interval tree).
- **One turnaround for all car types.** A van may need longer to clean than a sedan; a per-type value is a
  small change.
- **Returns more than 1 hour late** are not handled by the system (see above).
- **No specific car** is assigned at booking. If customers could choose a specific car (licence plate), the peak
  rule would no longer be enough and assignment would have to happen at booking time.
- Not modelled: customers, prices, payment, locations, pickup/return, modifying a reservation, holds that expire.

## How this would look in production

- **Database as the source of truth.** One row per reservation. To prevent overbooking across many service
  instances: lock the type's inventory row (`SELECT … FOR UPDATE`) and run the same peak check inside the
  transaction, or model capacity as per-day slots with a `CHECK (booked <= capacity)` constraint.
  (A PostgreSQL exclusion constraint works directly only when reserving a specific car.)
- **Idempotency key** on the reserve request, so a client retry after a timeout does not book twice.
- **Audit trail**: reservation events (requested, confirmed, rejected, cancelled) written in the same
  transaction (transactional outbox), published for other services (billing, fleet).
- **Observability**: metrics for rejections by reason and lock wait time; trace id on every request.

## Use of AI

I used Claude as a pair programmer for the code and tests. I set the requirements, reviewed every decision, and added the turnaround rule for cleaning and late returns.
