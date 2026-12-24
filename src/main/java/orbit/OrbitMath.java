package orbit;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.hipparchus.geometry.euclidean.threed.Vector3D;
import org.orekit.utils.PVCoordinates;

/** Orbit computation, coordinate conversion, and pass prediction. */
public final class OrbitMath {
    private static final double EARTH_RADIUS = 6378.137; // km, WGS84 equatorial radius
    private static final double F = 1 / 298.257223563;
    private static final double E2 = F * (2 - F);

    private OrbitMath() { }

    public record Position(String id, double[] xyz, double lat, double lon,
                           double alt, double speed) { }
    public record Geodetic(double lat, double lon, double alt) { }

    // Public pass result is named to match the existing JavaScript API.
    public record Pass(String rise, String peak_time, String set,
                       double max_elevation, double duration_seconds,
                       boolean clipped_start, boolean clipped_end) { }

    /**
     * Orekit returns TEME position (meters) and velocity (meters/second).
     * Rotate the TEME vector using Greenwich mean sidereal time into an
     * approximate Earth-fixed frame; UTC approximates UT1 here.
     */
    public static Position position(Satellite satellite, Instant time) {
        PVCoordinates pv = satellite.propagate(time);
        Vector3D r = pv.getPosition().scalarMultiply(0.001);
        Vector3D v = pv.getVelocity().scalarMultiply(0.001);
        double theta = siderealAngle(time);
        double x = Math.cos(theta) * r.getX() + Math.sin(theta) * r.getY();
        double y = -Math.sin(theta) * r.getX() + Math.cos(theta) * r.getY();
        double z = r.getZ();
        Geodetic geo = geodetic(x, y, z);
        double speed = v.getNorm();
        if (!Double.isFinite(geo.alt()) || !Double.isFinite(speed) ||
                !Double.isFinite(geo.lat()) || !Double.isFinite(geo.lon()) ||
                geo.alt() < 0) {
            throw new IllegalArgumentException("Invalid or decayed orbital state");
        }
        return new Position(satellite.getId(), new double[]{x, y, z},
                geo.lat(), geo.lon(), geo.alt(), speed);
    }

    /** Vallado-style GMST polynomial (radians), using UTC in place of UT1. */
    static double siderealAngle(Instant time) {
        double jd = 2440587.5 + (time.getEpochSecond() + time.getNano() / 1e9) / 86400.0;
        double t = (jd - 2451545.0) / 36525.0;
        double seconds = -6.2e-6 * t * t * t + 0.093104 * t * t
                + (876600 * 3600.0 + 8640184.812866) * t + 67310.54841;
        double radians = seconds * Math.PI / 43200.0;
        double fullTurn = 2 * Math.PI;
        return ((radians % fullTurn) + fullTurn) % fullTurn;
    }

    /** Convert a Cartesian vector (km) to WGS84 latitude, longitude and altitude. */
    public static Geodetic geodetic(double x, double y, double z) {
        double horizontal = Math.hypot(x, y);
        double longitude = Math.atan2(y, x);
        if (horizontal < 1e-9) {
            return new Geodetic(Math.copySign(90, z), 0,
                    Math.abs(z) - EARTH_RADIUS * (1 - F));
        }
        double latitude = Math.atan2(z, horizontal * (1 - E2));
        for (int i = 0; i < 8; i++) {
            double n = EARTH_RADIUS / Math.sqrt(1 - E2 * Math.pow(Math.sin(latitude), 2));
            latitude = Math.atan2(z + E2 * n * Math.sin(latitude), horizontal);
        }
        double n = EARTH_RADIUS / Math.sqrt(1 - E2 * Math.pow(Math.sin(latitude), 2));
        double altitude = horizontal / Math.cos(latitude) - n;
        return new Geodetic(Math.toDegrees(latitude), Math.toDegrees(longitude), altitude);
    }

    /** Convert the observer's geodetic location at sea level to kilometers. */
    public static double[] observerXYZ(double lat, double lon) {
        double p = Math.toRadians(lat), l = Math.toRadians(lon);
        double n = EARTH_RADIUS / Math.sqrt(1 - E2 * Math.pow(Math.sin(p), 2));
        return new double[]{
            n * Math.cos(p) * Math.cos(l),
            n * Math.cos(p) * Math.sin(l),
            n * (1 - E2) * Math.sin(p)
        };
    }

    /** Angle of the satellite above a local observer's geometric horizon. */
    public static double elevation(Satellite satellite, Instant time, double lat, double lon) {
        double[] r = position(satellite, time).xyz();
        double[] o = observerXYZ(lat, lon);
        double x = r[0] - o[0], y = r[1] - o[1], z = r[2] - o[2];
        double p = Math.toRadians(lat), l = Math.toRadians(lon);
        double east = -Math.sin(l) * x + Math.cos(l) * y;
        double north = -Math.sin(p) * Math.cos(l) * x
                - Math.sin(p) * Math.sin(l) * y + Math.cos(p) * z;
        double up = Math.cos(p) * Math.cos(l) * x
                + Math.cos(p) * Math.sin(l) * y + Math.sin(p) * z;
        return Math.toDegrees(Math.atan2(up, Math.hypot(east, north)));
    }

    /** Calculate a 90-minute trajectory in 30-second steps (181 samples). */
    public static List<Position> trajectory(Satellite satellite, Instant time) {
        List<Position> points = new ArrayList<>();
        for (int seconds = 0; seconds <= 90 * 60; seconds += 30) {
            points.add(position(satellite, time.plusSeconds(seconds)));
        }
        return points;
    }

    /** Find the crossing of the elevation threshold by binary search. */
    private static Instant crossing(Satellite satellite, Instant a, Instant b,
                                    double lat, double lon, double minimum) {
        boolean aAbove = elevation(satellite, a, lat, lon) >= minimum;
        for (int i = 0; i < 5; i++) {
            Instant midpoint = a.plusNanos(Duration.between(a, b).toNanos() / 2);
            if ((elevation(satellite, midpoint, lat, lon) >= minimum) == aAbove) {
                a = midpoint;
            } else {
                b = midpoint;
            }
        }
        return a.plusNanos(Duration.between(a, b).toNanos() / 2);
    }

    private static Pass recordPass(Satellite satellite, Instant rise, Instant peakTime,
                                   double peak, Instant setting, double lat, double lon,
                                   boolean clippedStart, boolean clippedEnd) {
        Instant lower = peakTime.minusSeconds(20);
        if (lower.isBefore(rise)) lower = rise;
        Instant upper = peakTime.plusSeconds(20);
        if (upper.isAfter(setting)) upper = setting;
        for (Instant t = lower; !t.isAfter(upper); t = t.plusSeconds(1)) {
            double value = elevation(satellite, t, lat, lon);
            if (value > peak) {
                peak = value;
                peakTime = t;
            }
        }
        return new Pass(rise.toString(), peakTime.toString(), setting.toString(),
                peak, Duration.between(rise, setting).toNanos() / 1e9,
                clippedStart, clippedEnd);
    }

    /**
     * Detect visibility windows above 10 degrees, sampling every 20 seconds.
     * Refine crossings and local peak to approximately one second.
     */
    public static List<Pass> predictPasses(Satellite satellite, Instant start,
                                           double lat, double lon) {
        final double minimum = 10;
        Instant end = start.plus(Duration.ofHours(24));
        List<Pass> passes = new ArrayList<>();
        Instant previousTime = start;
        double previous = elevation(satellite, start, lat, lon);
        Instant rise = previous >= minimum ? start : null;
        boolean clipped = rise != null;
        double peak = previous;
        Instant peakTime = start;
        for (Instant time = start.plusSeconds(20); !time.isAfter(end); time = time.plusSeconds(20)) {
            double value = elevation(satellite, time, lat, lon);
            if (previous < minimum && value >= minimum) {
                rise = crossing(satellite, previousTime, time, lat, lon, minimum);
                peak = value;
                peakTime = time;
                clipped = false;
            } else if (previous >= minimum && value < minimum && rise != null) {
                Instant setting = crossing(satellite, previousTime, time, lat, lon, minimum);
                passes.add(recordPass(satellite, rise, peakTime, peak, setting, lat, lon, clipped, false));
                rise = null;
            }
            if (rise != null && value > peak) {
                peak = value;
                peakTime = time;
            }
            previous = value;
            previousTime = time;
        }
        if (rise != null) {
            passes.add(recordPass(satellite, rise, peakTime, peak, end, lat, lon, clipped, true));
        }
        return passes;
    }
}
