package carrental;

import java.util.List;
import java.util.UUID;

/**
 * A car of {@code type} is out of service. {@code affected}: the reservations that no longer fit because of it,
 * in pickup order, so the staff can call those customers (another day, another type, an upgrade). They are not
 * cancelled automatically; that decision stays with people.
 */
public record Breakdown(UUID id, CarType type, List<Reservation> affected) {

    public Breakdown {
        affected = List.copyOf(affected);
    }
}
