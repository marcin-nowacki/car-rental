package carrental;

import carrental.Reservation.Status;
import carrental.ReservationResult.Confirmed;
import carrental.ReservationResult.Rejected;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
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

/** What happens after booking: pickup, return, cancelling, a customer who does not come. */
class RentalLifecycleTest {

    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

    /** A clock the test moves forward by hand. */
    private static final class TestClock extends Clock {
        private Instant now;

        TestClock(LocalDateTime start) {
            now = start.atZone(BERLIN).toInstant();
        }

        void set(LocalDateTime t) {
            now = t.atZone(BERLIN).toInstant();
        }

        @Override
        public ZoneId getZone() {
            return BERLIN;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private TestClock clock;

    @BeforeEach
    void startOnFirstMarch() {
        clock = new TestClock(march(1, 8, 0));
    }

    private RentalAgency agency(CarType type, int cars) {
        return new RentalAgency(new Fleet(Map.of(type, cars)), clock);   // standard rules: 1 h each
    }

    private static LocalDateTime march(int day, int hour, int minute) {
        return LocalDateTime.of(2027, 3, day, hour, minute);
    }

    private static Reservation confirmed(ReservationResult result) {
        return assertInstanceOf(Confirmed.class, result).reservation();
    }

    @Nested
    @DisplayName("A customer who does not come")
    class NoShow {

        @Test
        void afterOneHourWithoutPickupTheCarGoesBackToThePool() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 3));
            clock.set(march(10, 9, 59));
            assertEquals(List.of(), agency.releaseNoShows());   // still within the hour
            clock.set(march(10, 10, 0));
            List<Reservation> gone = agency.releaseNoShows();
            assertEquals(List.of(r.id()), gone.stream().map(Reservation::id).toList());
            assertEquals(Status.NO_SHOW, agency.find(r.id()).orElseThrow().status());
            confirmed(agency.reserve(CarType.SUV, march(10, 11, 0), 2));   // the SUV can be rented again
        }

        @Test
        void aPickedUpCarIsNeverANoShow() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 3));
            clock.set(march(10, 9, 30));
            agency.pickUp(r.id());
            clock.set(march(10, 12, 0));
            assertEquals(List.of(), agency.releaseNoShows());
            assertInstanceOf(Rejected.class, agency.reserve(CarType.SUV, march(11, 9, 0), 1));
        }

        @Test
        void aNoShowCannotBePickedUpAnyMore() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 1));
            clock.set(march(10, 10, 30));
            agency.releaseNoShows();
            assertThrows(IllegalStateException.class, () -> agency.pickUp(r.id()));
        }
    }

    @Nested
    @DisplayName("Pickup and return")
    class PickupAndReturn {

        @Test
        void anEarlyReturnFreesTheCarAfterCleaningOnly() {
            var agency = agency(CarType.VAN, 1);
            Reservation r = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 5));   // agreed: back on the 15th
            clock.set(march(10, 9, 0));
            agency.pickUp(r.id());
            clock.set(march(12, 15, 0));
            agency.returnCar(r.id());   // back 3 days early
            // free after 1 h cleaning (16:00); no late margin is needed, the car is already here
            assertInstanceOf(Rejected.class, agency.reserve(CarType.VAN, march(12, 15, 59), 1));
            confirmed(agency.reserve(CarType.VAN, march(12, 16, 0), 1));
        }

        @Test
        void aReturnWithinTheMarginChangesNothingForTheNextCustomer() {
            var agency = agency(CarType.VAN, 1);
            Reservation first = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));   // back 11th 09:00
            confirmed(agency.reserve(CarType.VAN, march(11, 11, 0), 1));   // planned with 2 h after it
            clock.set(march(10, 9, 0));
            agency.pickUp(first.id());
            clock.set(march(11, 9, 50));   // 50 minutes late: inside the 1 h margin
            assertEquals(Status.RETURNED, agency.returnCar(first.id()).status());
        }

        @Test
        void aReturnLaterThanTheMarginKeepsTheCarUntilItIsCleaned() {
            var agency = agency(CarType.VAN, 1);
            Reservation r = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));   // due back 11th 09:00
            clock.set(march(10, 9, 0));
            agency.pickUp(r.id());
            clock.set(march(11, 10, 30));
            // Not back yet, 90 minutes late. The plan still says "free from 11:00" (09:00 + 1 h margin + 1 h
            // cleaning): finding another car for a customer at 11:00 is the staff's job.
            assertEquals(1, agency.available(CarType.VAN, march(11, 11, 0), 1));
            agency.returnCar(r.id());   // back at 10:30: cleaned until 11:30
            assertEquals(0, agency.available(CarType.VAN, march(11, 11, 0), 1));
            assertEquals(1, agency.available(CarType.VAN, march(11, 11, 30), 1));
        }

        @Test
        void pickupBeforeTheStartIsRefused() {
            var agency = agency(CarType.VAN, 1);
            Reservation r = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));
            clock.set(march(10, 8, 59));
            assertThrows(IllegalStateException.class, () -> agency.pickUp(r.id()));
        }

        @Test
        void pickupIsAllowedUntilTheNoShowLimitEvenWithoutTheScheduler() {
            var agency = agency(CarType.VAN, 2);   // two vans: a car is here, only the time decides
            Reservation inTime = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));
            Reservation late = confirmed(agency.reserve(CarType.VAN, march(12, 9, 0), 1));
            clock.set(march(10, 9, 59));
            agency.pickUp(inTime.id());   // 59 minutes after the start: still fine
            clock.set(march(12, 10, 0));  // 1 hour after the start, releaseNoShows() has not run
            var refused = assertThrows(IllegalStateException.class, () -> agency.pickUp(late.id()));
            assertTrue(refused.getMessage().contains("only until"), refused.getMessage());
            assertFalse(agency.cancel(late.id()));   // too late to cancel too: it is a no-show
            assertEquals(Status.RESERVED, agency.find(late.id()).orElseThrow().status());   // the scheduler marks it
            assertEquals(List.of(late.id()), agency.releaseNoShows().stream().map(Reservation::id).toList());
        }

        @Test
        void noPickupOnceTheRentalHasEndedEvenWithALongNoShowLimit() {
            var rules = new RentalRules(Duration.ofHours(1), Duration.ofHours(1), Duration.ofDays(3));
            var agency = new RentalAgency(new Fleet(Map.of(CarType.VAN, 2)), clock, rules);
            Reservation a = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));
            Reservation b = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));
            clock.set(march(11, 8, 59));
            agency.pickUp(a.id());
            clock.set(march(11, 9, 0));   // the agreed end: too late, whatever the no-show limit
            var refused = assertThrows(IllegalStateException.class, () -> agency.pickUp(b.id()));
            assertTrue(refused.getMessage().contains("only until"), refused.getMessage());
        }

        @Test
        void aReservationNeedsSomeTimeToBePickedUp() {
            assertThrows(IllegalArgumentException.class,
                    () -> new RentalRules(Duration.ZERO, Duration.ZERO, Duration.ZERO));
        }

        @Test
        void onlyTheAllowedStepsExist() {
            var agency = agency(CarType.VAN, 1);
            Reservation r = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));
            clock.set(march(10, 9, 0));
            assertThrows(IllegalStateException.class, () -> agency.returnCar(r.id()));   // never picked up
            agency.pickUp(r.id());
            assertThrows(IllegalStateException.class, () -> agency.pickUp(r.id()));      // twice
            agency.returnCar(r.id());
            assertThrows(IllegalStateException.class, () -> agency.returnCar(r.id()));    // twice
            assertThrows(NoSuchElementException.class, () -> agency.pickUp(java.util.UUID.randomUUID()));
        }
    }

    @Nested
    @DisplayName("Cleaning time per car type")
    class CleaningPerType {

        @Test
        void aVanCanTakeLongerToCleanThanTheOthers() {
            var rules = RentalRules.STANDARD.withCleaning(CarType.VAN, Duration.ofHours(3));
            var agency = new RentalAgency(new Fleet(Map.of(CarType.VAN, 1, CarType.SEDAN, 1)), clock, rules);
            // van back 11th 10:00, then +1 h margin +3 h cleaning; sedan: +1 h margin +1 h cleaning (default)
            confirmed(agency.reserve(CarType.VAN, march(10, 10, 0), 1));
            confirmed(agency.reserve(CarType.SEDAN, march(10, 10, 0), 1));
            assertInstanceOf(Rejected.class, agency.reserve(CarType.VAN, march(11, 13, 59), 1));
            confirmed(agency.reserve(CarType.VAN, march(11, 14, 0), 1));
            confirmed(agency.reserve(CarType.SEDAN, march(11, 12, 0), 1));
        }

        @Test
        void anEarlyReturnUsesTheTypesOwnCleaningTime() {
            var rules = RentalRules.STANDARD.withCleaning(CarType.VAN, Duration.ofHours(3));
            var agency = new RentalAgency(new Fleet(Map.of(CarType.VAN, 1)), clock, rules);
            Reservation r = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 5));
            clock.set(march(10, 9, 0));
            agency.pickUp(r.id());
            clock.set(march(12, 15, 0));
            agency.returnCar(r.id());
            assertInstanceOf(Rejected.class, agency.reserve(CarType.VAN, march(12, 17, 59), 1));
            confirmed(agency.reserve(CarType.VAN, march(12, 18, 0), 1));
        }

        @Test
        void typesWithoutTheirOwnTimeUseTheDefault() {
            var rules = RentalRules.STANDARD.withCleaning(CarType.VAN, Duration.ofHours(3));
            assertEquals(Duration.ofHours(3), rules.cleaningFor(CarType.VAN));
            assertEquals(Duration.ofHours(1), rules.cleaningFor(CarType.SUV));
            // the original is unchanged
            assertEquals(Duration.ofHours(1), RentalRules.STANDARD.cleaningFor(CarType.VAN));
            assertThrows(IllegalArgumentException.class, () -> rules.withCleaning(CarType.SUV, Duration.ofHours(-1)));
        }
    }

    @Nested
    @DisplayName("Cancelling")
    class Cancelling {

        @Test
        void aPickedUpCarCannotBeCancelled() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 3));
            clock.set(march(10, 9, 0));
            agency.pickUp(r.id());
            assertFalse(agency.cancel(r.id()));
            assertEquals(Status.PICKED_UP, agency.find(r.id()).orElseThrow().status());
            assertInstanceOf(Rejected.class, agency.reserve(CarType.SUV, march(10, 9, 0), 1));   // the car is still out
            clock.set(march(13, 9, 0));
            assertEquals(Status.RETURNED, agency.returnCar(r.id()).status());   // the return can still be recorded
        }

        @Test
        void aCustomerCanStillCancelAfterTheStartWithinThePickupTime() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 1));
            clock.set(march(10, 9, 30));   // after the start, before the 1 hour limit
            assertTrue(agency.cancel(r.id()));
            assertEquals(Status.CANCELLED, agency.find(r.id()).orElseThrow().status());
            confirmed(agency.reserve(CarType.SUV, march(10, 9, 30), 1));   // the car is free again at once
        }

        @Test
        void aCancelledReservationAllowsNoFurtherSteps() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 1));
            assertTrue(agency.cancel(r.id()));
            clock.set(march(10, 9, 0));
            assertThrows(IllegalStateException.class, () -> agency.pickUp(r.id()));
            assertThrows(IllegalStateException.class, () -> agency.returnCar(r.id()));
            clock.set(march(10, 10, 0));
            assertEquals(List.of(), agency.releaseNoShows());   // a cancelled one never becomes a no-show
            assertEquals(Status.CANCELLED, agency.find(r.id()).orElseThrow().status());
        }

        @Test
        void cancellingAReturnedCarDoesNotCutTheCleaning() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 1));
            clock.set(march(10, 9, 0));
            agency.pickUp(r.id());
            clock.set(march(11, 9, 0));
            agency.returnCar(r.id());   // cleaning until 10:00
            assertFalse(agency.cancel(r.id()));
            assertInstanceOf(Rejected.class, agency.reserve(CarType.SUV, march(11, 9, 30), 1));
            confirmed(agency.reserve(CarType.SUV, march(11, 10, 0), 1));
        }

        @Test
        void aNoShowStaysANoShow() {
            var agency = agency(CarType.SUV, 1);
            Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 1));
            clock.set(march(10, 10, 0));
            agency.releaseNoShows();
            assertFalse(agency.cancel(r.id()));
            assertEquals(Status.NO_SHOW, agency.find(r.id()).orElseThrow().status());
        }

        @Test
        void cancelAndPickupAtTheSameTimeHaveExactlyOneWinner() throws Exception {
            for (int round = 0; round < 200; round++) {
                clock.set(march(1, 8, 0));
                var agency = agency(CarType.SUV, 1);
                Reservation r = confirmed(agency.reserve(CarType.SUV, march(10, 9, 0), 1));
                clock.set(march(10, 9, 0));   // set before the threads start
                var go = new CountDownLatch(1);
                try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    Future<Boolean> cancelled = pool.submit(() -> {
                        go.await();
                        return agency.cancel(r.id());
                    });
                    Future<Boolean> pickedUp = pool.submit(() -> {
                        go.await();
                        try {
                            agency.pickUp(r.id());
                            return true;
                        } catch (IllegalStateException cancelledFirst) {   // anything else fails the test
                            assertTrue(cancelledFirst.getMessage().contains("CANCELLED"), cancelledFirst.getMessage());
                            return false;
                        }
                    });
                    go.countDown();
                    boolean c = cancelled.get(5, TimeUnit.SECONDS);
                    boolean p = pickedUp.get(5, TimeUnit.SECONDS);
                    assertTrue(c ^ p, "exactly one of cancel and pickup must win");
                    if (c) {
                        assertEquals(Status.CANCELLED, agency.find(r.id()).orElseThrow().status());
                        assertEquals(1, agency.available(CarType.SUV, march(10, 9, 0), 1));
                    } else {
                        assertEquals(Status.PICKED_UP, agency.find(r.id()).orElseThrow().status());
                        assertEquals(0, agency.available(CarType.SUV, march(10, 9, 0), 1));
                    }
                }
            }
        }
    }
}
