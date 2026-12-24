package orbit;

import java.time.Instant;
import java.util.Map;
import org.orekit.propagation.analytical.tle.TLE;
import org.orekit.propagation.analytical.tle.TLEPropagator;
import org.orekit.utils.PVCoordinates;

/** A single catalog entry: its name, orbital elements, and SGP4/SDP4 model. */
public class Satellite {
    private final String name;
    private final TLE elements;
    private final TLEPropagator propagator;

    public Satellite(String name, String line1, String line2) {
        this.name = name;
        elements = new TLE(line1, line2, OrbitalTime.utc());
        if (elements.getMeanMotion() <= 0) {
            throw new IllegalArgumentException("Invalid mean motion");
        }
        propagator = TLEPropagator.selectExtrapolator(elements);
    }

    public String getId() {
        return Integer.toString(elements.getSatelliteNumber());
    }

    public String getName() {
        return name;
    }

    public Instant getEpoch() {
        return Instant.parse(elements.getDate().toString(OrbitalTime.utc()) + "Z");
    }

    /** TLEPropagator implementations are mutable, so protect concurrent access. */
    public synchronized PVCoordinates propagate(Instant time) {
        return propagator.getPVCoordinates(OrbitalTime.absolute(time));
    }

    public Map<String, Object> summary() {
        return Map.of(
            "id", getId(),
            "name", name,
            "epoch", getEpoch().toString(),
            "inclination", Math.toDegrees(elements.getI()),
            "period", 2 * Math.PI / elements.getMeanMotion() / 60,
            "eccentricity", elements.getE()
        );
    }
}
