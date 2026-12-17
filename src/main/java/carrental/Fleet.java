package carrental;

import java.util.EnumMap;
import java.util.Map;

/**
 * How many cars of each type the rental office has, as given at the start. Immutable; a type that is not listed
 * has 0 cars.
 */
public final class Fleet {

    private final Map<CarType, Integer> cars;

    public Fleet(Map<CarType, Integer> cars) {
        var copy = new EnumMap<CarType, Integer>(CarType.class);
        cars.forEach((type, count) -> {
            if (count < 0) {
                throw new IllegalArgumentException("negative number of cars for " + type);
            }
            copy.put(type, count);
        });
        this.cars = copy;
    }

    public int count(CarType type) {
        return cars.getOrDefault(type, 0);
    }
}
