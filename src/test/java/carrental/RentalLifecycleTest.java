package carrental;

import carrental.Reservation.Status;
import carrental.ReservationResult.Confirmed;
import carrental.ReservationResult.Rejected;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What happens after booking: pickup, return, a customer who does not come, a car that breaks. */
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
            confirmed(agency.reserve(CarType.VAN, march(11, 11, 0), 1));                     // planned with 2 h after it
            clock.set(march(10, 9, 0));
            agency.pickUp(first.id());
            clock.set(march(11, 9, 50));   // 50 minutes late: inside the 1 h margin
            assertEquals(Status.RETURNED, agency.returnCar(first.id()).status());
        }

        @Test
        void pickupBeforeTheStartIsRefused() {
            var agency = agency(CarType.VAN, 1);
            Reservation r = confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));
            clock.set(march(10, 8, 59));
            assertThrows(IllegalStateException.class, () -> agency.pickUp(r.id()));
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
            var rules = RentalRules.STANDARD.withCleaning(CarType.VAN, java.time.Duration.ofHours(3));
            var agency = new RentalAgency(new Fleet(Map.of(CarType.VAN, 1, CarType.SEDAN, 1)), clock, rules);
            confirmed(agency.reserve(CarType.VAN, march(10, 10, 0), 1));     // van back 11th 10:00, +1 h margin +3 h cleaning
            confirmed(agency.reserve(CarType.SEDAN, march(10, 10, 0), 1));   // sedan: +1 h margin +1 h cleaning (default)
            assertInstanceOf(Rejected.class, agency.reserve(CarType.VAN, march(11, 13, 59), 1));
            confirmed(agency.reserve(CarType.VAN, march(11, 14, 0), 1));
            confirmed(agency.reserve(CarType.SEDAN, march(11, 12, 0), 1));
        }

        @Test
        void anEarlyReturnUsesTheTypesOwnCleaningTime() {
            var rules = RentalRules.STANDARD.withCleaning(CarType.VAN, java.time.Duration.ofHours(3));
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
            var rules = RentalRules.STANDARD.withCleaning(CarType.VAN, java.time.Duration.ofHours(3));
            assertEquals(java.time.Duration.ofHours(3), rules.cleaningFor(CarType.VAN));
            assertEquals(java.time.Duration.ofHours(1), rules.cleaningFor(CarType.SUV));
            assertEquals(java.time.Duration.ofHours(1), RentalRules.STANDARD.cleaningFor(CarType.VAN));   // the original is unchanged
            assertThrows(IllegalArgumentException.class, () -> rules.withCleaning(CarType.SUV, java.time.Duration.ofHours(-1)));
        }
    }

    @Nested
    @DisplayName("A car that breaks")
    class OutOfService {

        @Test
        void aBrokenCarCannotBeBookedUntilRepaired() {
            var agency = agency(CarType.SEDAN, 1);
            Breakdown b = agency.carOutOfService(CarType.SEDAN);
            assertEquals(List.of(), b.affected());
            assertInstanceOf(Rejected.class, agency.reserve(CarType.SEDAN, march(20, 9, 0), 1));   // end unknown: no date is safe
            clock.set(march(5, 12, 0));
            assertTrue(agency.carRepaired(b));
            assertFalse(agency.carRepaired(b));   // only once
            confirmed(agency.reserve(CarType.SEDAN, march(5, 12, 0), 1));
        }

        @Test
        void itListsTheReservationsThatNoLongerFitInPickupOrder() {
            var agency = agency(CarType.SEDAN, 2);
            Reservation early = confirmed(agency.reserve(CarType.SEDAN, march(10, 9, 0), 2));
            Reservation late = confirmed(agency.reserve(CarType.SEDAN, march(11, 9, 0), 2));
            Reservation other = confirmed(agency.reserve(CarType.SEDAN, march(20, 9, 0), 1));   // alone: still fits
            Breakdown b = agency.carOutOfService(CarType.SEDAN);
            assertEquals(List.of(late.id()), b.affected().stream().map(Reservation::id).toList());
            assertTrue(agency.find(early.id()).isPresent());   // nothing is cancelled: the staff decides
            assertTrue(agency.find(other.id()).isPresent());
        }

        @Test
        void aCustomerWhoHasACarIsNeverAffected() {
            var agency = agency(CarType.SEDAN, 2);
            Reservation driving = confirmed(agency.reserve(CarType.SEDAN, march(1, 8, 0), 5));
            Reservation waiting = confirmed(agency.reserve(CarType.SEDAN, march(2, 9, 0), 1));
            agency.pickUp(driving.id());
            Breakdown b = agency.carOutOfService(CarType.SEDAN);
            assertEquals(List.of(waiting.id()), b.affected().stream().map(Reservation::id).toList());
        }

        @Test
        void otherTypesAreNotTouched() {
            var agency = new RentalAgency(new Fleet(Map.of(CarType.SEDAN, 1, CarType.VAN, 1)), clock);
            agency.carOutOfService(CarType.SEDAN);
            confirmed(agency.reserve(CarType.VAN, march(10, 9, 0), 1));
        }

        @Test
        void aRepairedCarCountsAgainFromTheRepairOn() {
            var agency = agency(CarType.SEDAN, 1);
            Breakdown b = agency.carOutOfService(CarType.SEDAN);
            clock.set(march(3, 8, 0));
            agency.carRepaired(b);
            assertEquals(1, agency.available(CarType.SEDAN, march(3, 8, 0), 1));
        }
    }
}
