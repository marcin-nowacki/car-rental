package carrental;

import carrental.ReservationResult.Confirmed;
import carrental.ReservationResult.Reason;
import carrental.ReservationResult.Rejected;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RentalAgencyTest {

    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    /** "Now" in every test: 1 March 2027, 08:00 in Berlin. A fixed clock makes the tests repeatable. */
    private static final Clock NOW = Clock.fixed(LocalDateTime.of(2027, 3, 1, 8, 0).atZone(BERLIN).toInstant(), BERLIN);

    /** With the standard turnaround: a car is free again 2 hours after its agreed return. */
    private static RentalAgency agency(int sedans, int suvs, int vans) {
        return new RentalAgency(new Fleet(Map.of(CarType.SEDAN, sedans, CarType.SUV, suvs, CarType.VAN, vans)), NOW);
    }

    private static LocalDateTime march(int day, int hour, int minute) {
        return LocalDateTime.of(2027, 3, day, hour, minute);
    }

    private static LocalDateTime march(int day, int hour) {
        return LocalDateTime.of(2027, 3, day, hour, 0);
    }

    private static Reservation confirmed(ReservationResult result) {
        return assertInstanceOf(Confirmed.class, result).reservation();
    }

    private static void rejected(ReservationResult result, Reason reason) {
        assertEquals(reason, assertInstanceOf(Rejected.class, result).reason());
    }

    @Nested
    @DisplayName("Requirement: reserve a car of a type at a date and time for a number of days")
    class Reserving {

        @ParameterizedTest
        @EnumSource(CarType.class)
        void reservesEachType(CarType type) {
            Reservation r = confirmed(agency(1, 1, 1).reserve(type, march(10, 9), 3));
            assertEquals(type, r.type());
            assertEquals(march(10, 9).atZone(BERLIN).toInstant(), r.period().start());
            assertEquals(march(13, 9).atZone(BERLIN).toInstant(), r.period().end());
        }

        @Test
        void aReservationCanBeFoundByItsId() {
            var agency = agency(1, 0, 0);
            Reservation r = confirmed(agency.reserve(CarType.SEDAN, march(10, 9), 1));
            assertEquals(r, agency.find(r.id()).orElseThrow());
        }

        @Test
        void zeroOrNegativeDaysIsAProgrammingError() {
            var agency = agency(1, 1, 1);
            assertThrows(IllegalArgumentException.class, () -> agency.reserve(CarType.SUV, march(10, 9), 0));
            assertThrows(IllegalArgumentException.class, () -> agency.reserve(CarType.SUV, march(10, 9), -2));
        }

        @Test
        void theStartMustNotBeInThePast() {
            rejected(agency(1, 1, 1).reserve(CarType.SUV, march(1, 7), 1), Reason.START_IN_PAST);
            confirmed(agency(1, 1, 1).reserve(CarType.SUV, march(1, 8), 1));   // exactly now is fine
        }

        @Test
        void oneDayAcrossTheClockChangeEndsAtTheSameLocalTime() {
            // In Berlin, 28 March 2027 is 23 hours long (summer time starts). One rental day still ends at 10:00.
            Reservation r = confirmed(agency(1, 1, 1).reserve(CarType.VAN, march(27, 10), 2));
            assertEquals(march(29, 10).atZone(BERLIN).toInstant(), r.period().end());
            assertEquals(Duration.ofHours(47), Duration.between(r.period().start(), r.period().end()));
        }

        @Test
        void aStartTimeThatDoesNotExistIsRefused() {
            // 28 March 2027: clocks jump from 02:00 to 03:00 in Berlin, so 02:30 never happens
            assertThrows(IllegalArgumentException.class,
                    () -> RentalPeriod.of(LocalDateTime.of(2027, 3, 28, 2, 30), 1, BERLIN));
            var agency = agency(1, 1, 1);   // the agency passes it on, for booking and for the count
            assertThrows(IllegalArgumentException.class, () -> agency.reserve(CarType.VAN, march(28, 2, 30), 1));
            assertThrows(IllegalArgumentException.class, () -> agency.available(CarType.VAN, march(28, 2, 30), 1));
        }

        @Test
        void aStartTimeThatHappensTwiceMeansTheFirstOne() {
            // 31 October 2027: clocks go back from 03:00 to 02:00, so 02:30 happens twice; the first is summer time
            RentalPeriod p = RentalPeriod.of(LocalDateTime.of(2027, 10, 31, 2, 30), 1, BERLIN);
            assertEquals(Instant.parse("2027-10-31T00:30:00Z"), p.start());
        }

        @Test
        void anEndTimeThatDoesNotExistMovesForwardByTheSkippedHour() {
            // 27 March 02:30 + 1 day would be 28 March 02:30, which does not exist: Java moves it to 03:30
            RentalPeriod p = RentalPeriod.of(LocalDateTime.of(2027, 3, 27, 2, 30), 1, BERLIN);
            assertEquals(LocalDateTime.of(2027, 3, 28, 3, 30).atZone(BERLIN).toInstant(), p.end());
        }

        @Test
        void oneDayAcrossTheAutumnClockChangeLasts25Hours() {
            // In Berlin, 31 October 2027 is 25 hours long (summer time ends). One rental day still ends at 10:00.
            RentalPeriod p = RentalPeriod.of(LocalDateTime.of(2027, 10, 30, 10, 0), 1, BERLIN);
            assertEquals(LocalDateTime.of(2027, 10, 31, 10, 0).atZone(BERLIN).toInstant(), p.end());
            assertEquals(Duration.ofHours(25), Duration.between(p.start(), p.end()));
        }
    }

    @Nested
    @DisplayName("Requirement: three types, each with a limited number of cars")
    class Limits {

        @Test
        void noMoreReservationsThanCarsForTheSamePeriod() {
            var agency = agency(0, 2, 0);
            confirmed(agency.reserve(CarType.SUV, march(10, 9), 2));
            confirmed(agency.reserve(CarType.SUV, march(10, 9), 2));
            rejected(agency.reserve(CarType.SUV, march(10, 9), 2), Reason.NO_CAR_AVAILABLE);
        }

        @Test
        void aTypeWithNoCarsCanNeverBeReserved() {
            rejected(agency(1, 1, 0).reserve(CarType.VAN, march(10, 9), 1), Reason.NO_CAR_AVAILABLE);
        }

        @Test
        void typesDoNotShareCars() {
            var agency = agency(1, 1, 1);
            confirmed(agency.reserve(CarType.SEDAN, march(10, 9), 5));
            confirmed(agency.reserve(CarType.SUV, march(10, 9), 5));
            confirmed(agency.reserve(CarType.VAN, march(10, 9), 5));
            rejected(agency.reserve(CarType.SEDAN, march(12, 9), 1), Reason.NO_CAR_AVAILABLE);
        }

        @Test
        void aPartialOverlapIsStillAClash() {
            var agency = agency(1, 0, 0);
            confirmed(agency.reserve(CarType.SEDAN, march(10, 9), 3));   // 10th 09:00 to 13th 09:00
            rejected(agency.reserve(CarType.SEDAN, march(12, 18), 2), Reason.NO_CAR_AVAILABLE);
            rejected(agency.reserve(CarType.SEDAN, march(8, 9), 3), Reason.NO_CAR_AVAILABLE);
            rejected(agency.reserve(CarType.SEDAN, march(11, 9), 1), Reason.NO_CAR_AVAILABLE);   // inside
            rejected(agency.reserve(CarType.SEDAN, march(9, 9), 7), Reason.NO_CAR_AVAILABLE);    // around
        }

        @Test
        void withoutRulesACarReturnedAtTenCanLeaveAgainAtTen() {
            var agency = new RentalAgency(new Fleet(Map.of(CarType.SEDAN, 1)), NOW, RentalRules.NO_BUFFER);
            confirmed(agency.reserve(CarType.SEDAN, march(10, 10), 2));   // back on the 12th at 10:00
            confirmed(agency.reserve(CarType.SEDAN, march(12, 10), 1));
            confirmed(agency.reserve(CarType.SEDAN, march(8, 10), 2));    // back on the 10th at 10:00
        }

        @Test
        void countingOverlapsIsNotEnoughThePeakCounts() {
            // 2 vans: one out on the 10th-12th, one on the 14th-16th. A rental on the 11th-15th overlaps
            // both, but at no moment are more than 2 vans out, so it must be accepted.
            var agency = agency(0, 0, 2);
            confirmed(agency.reserve(CarType.VAN, march(10, 9), 2));
            confirmed(agency.reserve(CarType.VAN, march(14, 9), 2));
            confirmed(agency.reserve(CarType.VAN, march(11, 9), 4));
            // now on the 11th both vans are out: a further rental that touches the 11th must be refused
            rejected(agency.reserve(CarType.VAN, march(11, 12), 1), Reason.NO_CAR_AVAILABLE);
            // but from the 12th at noon to the 13th at noon one van is still free: the first van is back on the 12th
            // at 09:00 and ready at 11:00 (cleaning + margin), the third rental only starts on the 14th
            confirmed(agency.reserve(CarType.VAN, march(12, 12), 1));
        }

        @Test
        void availableCountsFreeCarsForTheWholePeriod() {
            var agency = agency(3, 0, 0);
            confirmed(agency.reserve(CarType.SEDAN, march(10, 9), 1));
            confirmed(agency.reserve(CarType.SEDAN, march(12, 9), 1));
            assertEquals(2, agency.available(CarType.SEDAN, march(10, 9), 3));   // never more than 1 out at once
            assertEquals(3, agency.available(CarType.SEDAN, march(20, 9), 3));
        }

        @Test
        void cancellingFreesTheCar() {
            var agency = agency(1, 0, 0);
            Reservation r = confirmed(agency.reserve(CarType.SEDAN, march(10, 9), 2));
            rejected(agency.reserve(CarType.SEDAN, march(10, 9), 2), Reason.NO_CAR_AVAILABLE);
            assertTrue(agency.cancel(r.id()));
            assertFalse(agency.cancel(r.id()));   // only once
            assertEquals(Reservation.Status.CANCELLED, agency.find(r.id()).orElseThrow().status());   // kept on record
            confirmed(agency.reserve(CarType.SEDAN, march(10, 9), 2));
        }
    }

    @Nested
    @DisplayName("Cleaning (1 h) and a margin for late returns (1 h) after every rental")
    class CleaningAndLateMargin {

        @Test
        void aCarReturnedAtTenIsFreeAgainAtTwelve() {
            var agency = agency(1, 0, 0);
            confirmed(agency.reserve(CarType.SEDAN, march(10, 10), 2));   // agreed return: 12th at 10:00
            rejected(agency.reserve(CarType.SEDAN, march(12, 10), 1), Reason.NO_CAR_AVAILABLE);
            rejected(agency.reserve(CarType.SEDAN, march(12, 11, 59), 1), Reason.NO_CAR_AVAILABLE);
            confirmed(agency.reserve(CarType.SEDAN, march(12, 12), 1));
        }

        @Test
        void theNewRentalNeedsCleaningAndMarginToo() {
            // a rental that would end at 10:00 cannot be squeezed in before a pickup at 11:00
            var agency = agency(1, 0, 0);
            confirmed(agency.reserve(CarType.SEDAN, march(12, 11), 1));
            rejected(agency.reserve(CarType.SEDAN, march(11, 10), 1), Reason.NO_CAR_AVAILABLE);   // back 12th 10:00
            confirmed(agency.reserve(CarType.SEDAN, march(11, 9), 1));    // back 12th 09:00, free 11:00
        }

        @Test
        void theTimesCanBeSetPerOffice() {
            var slow = new RentalRules(Duration.ofHours(2), Duration.ofHours(2), Duration.ofHours(1));
            var agency = new RentalAgency(new Fleet(Map.of(CarType.VAN, 1)), NOW, slow);
            confirmed(agency.reserve(CarType.VAN, march(10, 10), 1));
            rejected(agency.reserve(CarType.VAN, march(11, 13), 1), Reason.NO_CAR_AVAILABLE);
            confirmed(agency.reserve(CarType.VAN, march(11, 14), 1));
        }

        @Test
        void negativeTimesAreRefused() {
            assertThrows(IllegalArgumentException.class,
                    () -> new RentalRules(Duration.ofHours(-1), Duration.ZERO, Duration.ZERO));
        }
    }

    @Nested
    @DisplayName("Many customers at the same time")
    class Concurrency {

        @Test
        void neverMoreConfirmedThanCarsUnderParallelRequests() throws Exception {
            int cars = 3;
            int customers = 64;
            var agency = agency(0, cars, 0);
            var ready = new CountDownLatch(customers);
            var go = new CountDownLatch(1);
            List<Future<ReservationResult>> results = new ArrayList<>();
            // one virtual thread per customer, so all 64 really wait at the start line together
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    for (int i = 0; i < customers; i++) {
                        results.add(pool.submit(() -> {
                            ready.countDown();
                            go.await();   // all start together, to make a race as likely as possible
                            return agency.reserve(CarType.SUV, march(10, 9), 2);
                        }));
                    }
                    assertTrue(ready.await(5, TimeUnit.SECONDS));
                } finally {
                    go.countDown();
                }
                long ok = 0;
                for (var f : results) {
                    ReservationResult result = f.get(5, TimeUnit.SECONDS);
                    if (result instanceof Confirmed) {
                        ok++;
                    } else {
                        rejected(result, Reason.NO_CAR_AVAILABLE);
                    }
                }
                assertEquals(cars, ok);
            }
        }
    }

    @Nested
    @DisplayName("The peak calculation on its own")
    class Peak {

        private static RentalPeriod van(int fromDay, int toDay) {
            return new RentalPeriod(at(fromDay), at(toDay));
        }

        private static Instant at(int day) {
            return march(day, 0).atZone(BERLIN).toInstant();
        }

        @Test
        void onlyTheAskedPeriodCounts() {
            // three vans out on the 1st-3rd, but we ask about the 5th-7th: nothing in use there
            var list = List.of(van(1, 3), van(1, 3), van(1, 3), van(6, 8));
            assertEquals(1, CarPool.peakTaken(list, new RentalPeriod(at(5), at(7))));
        }

        @Test
        void touchingEndsDoNotAddUp() {
            var list = List.of(van(1, 3), van(3, 5), van(5, 7));
            assertEquals(1, CarPool.peakTaken(list, new RentalPeriod(at(1), at(7))));
        }

        @Test
        void agreesWithCountingMinuteByMinuteOnRandomData() {
            // A slow but obviously right answer: count the periods at every minute of the window, take the
            // highest. On whole minutes, with half-open periods, checking each minute is enough.
            var random = new Random(42);   // fixed seed: the same data every run
            for (int round = 0; round < 2_000; round++) {
                List<RentalPeriod> taken = new ArrayList<>();
                for (int i = random.nextInt(8); i > 0; i--) {
                    int from = random.nextInt(100);
                    taken.add(minutes(from, from + 1 + random.nextInt(40)));
                }
                int from = random.nextInt(100);
                int to = from + 1 + random.nextInt(40);
                int slow = 0;
                for (int t = from; t < to; t++) {
                    int at = t;
                    slow = Math.max(slow, (int) taken.stream()
                            .filter(p -> p.overlaps(minutes(at, at + 1))).count());
                }
                assertEquals(slow, CarPool.peakTaken(taken, minutes(from, to)), "round " + round);
            }
        }

        private static RentalPeriod minutes(int from, int to) {
            return new RentalPeriod(Instant.ofEpochSecond(from * 60L), Instant.ofEpochSecond(to * 60L));
        }

        @Test
        void nestedPeriodsAddUp() {
            var list = List.of(van(1, 10), van(2, 9), van(3, 4), van(5, 6));
            assertEquals(3, CarPool.peakTaken(list, new RentalPeriod(at(1), at(10))));
        }
    }
}
