package orbit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class OrbitTest {
    private static SatelliteCatalog catalog;
    private static Satellite iss;
    private static Instant reference;

    @BeforeAll
    static void setup() {
        catalog = new SatelliteCatalog(true, Path.of(".cache-test"));
        SatelliteCatalog.Catalog stations = catalog.get("stations");
        iss = stations.satellites().get("25544");
        reference = Instant.parse((String) stations.meta().get("reference_time"));
        assertNotNull(iss);
    }

    @Test
    void snapshotGroups() {
        for (String group : SatelliteCatalog.GROUPS.keySet()) {
            SatelliteCatalog.Catalog data = catalog.get(group);
            assertFalse(data.satellites().isEmpty());
            assertEquals("historical", data.meta().get("mode"));
            assertEquals(data.satellites().size(), data.meta().get("count"));
        }
    }

    @Test
    void rejectsBadTles() {
        assertThrows(IllegalArgumentException.class,
                () -> SatelliteCatalog.parseTles("<html>not a catalog</html>"));
    }

    @Test
    void issOrbitPlausibility() {
        OrbitMath.Position p = OrbitMath.position(iss, reference);
        assertTrue(p.alt() > 300 && p.alt() < 500, "ISS altitude " + p.alt());
        assertTrue(p.speed() > 7 && p.speed() < 8.5, "ISS speed " + p.speed());
        assertTrue(Math.abs(p.lat()) < 52);
        assertTrue(Math.abs(p.lon()) <= 180);
    }

    @Test
    void coordinateRoundTrip() {
        for (double[] pair : new double[][]{{47.6062, -122.3321}, {0, 0}, {-30, 170}, {90, 0}}) {
            double[] xyz = OrbitMath.observerXYZ(pair[0], pair[1]);
            OrbitMath.Geodetic result = OrbitMath.geodetic(xyz[0], xyz[1], xyz[2]);
            assertEquals(pair[0], result.lat(), 1e-6);
            assertEquals(pair[1], result.lon(), 1e-6);
            assertEquals(0, result.alt(), 1e-5);
        }
    }

    @Test
    void trajectory() {
        List<OrbitMath.Position> points = OrbitMath.trajectory(iss, reference);
        assertEquals(181, points.size());
        assertArrayEquals(OrbitMath.position(iss, reference).xyz(), points.get(0).xyz(), 1e-7);
        assertNotEquals(points.get(0).lon(), points.get(180).lon());
    }

    @Test
    void predictPasses() {
        List<OrbitMath.Pass> passes = OrbitMath.predictPasses(iss, reference, 47.6062, -122.3321);
        assertFalse(passes.isEmpty());
        Instant previous = reference;
        for (OrbitMath.Pass pass : passes) {
            Instant rise = Instant.parse(pass.rise());
            Instant peak = Instant.parse(pass.peak_time());
            Instant end = Instant.parse(pass.set());
            assertFalse(rise.isBefore(previous));
            assertFalse(peak.isBefore(rise));
            assertFalse(end.isBefore(peak));
            assertFalse(end.isAfter(reference.plus(Duration.ofHours(24))));
            assertTrue(pass.max_elevation() >= 10 && pass.max_elevation() <= 90);
            if (!pass.clipped_start()) {
                assertEquals(10, OrbitMath.elevation(iss, rise, 47.6062, -122.3321), 0.5);
            }
            if (!pass.clipped_end()) {
                assertEquals(10, OrbitMath.elevation(iss, end, 47.6062, -122.3321), 0.5);
            }
            previous = end;
        }
    }

    @Test
    void apiAndStaticResources() throws Exception {
        try (OrbitServer server = new OrbitServer("127.0.0.1", 0, catalog)) {
            server.start();
            String base = "http://127.0.0.1:" + server.getPort();
            HttpClient client = HttpClient.newHttpClient();
            assertEquals(200, get(client, base + "/").statusCode());
            assertEquals(200, get(client, base + "/static/style.css").statusCode());
            assertEquals(200, get(client, base + "/static/app.js").statusCode());
            assertEquals("Java", json(get(client, base + "/api/health")).get("backend").getAsString());
            assertTrue(json(get(client, base + "/api/catalog")).getAsJsonArray("satellites").size() > 0);
            String args = "?group=stations&id=25544&time=" + reference;
            assertTrue(json(get(client, base + "/api/positions" + args)).getAsJsonArray("positions").size() > 0);
            assertEquals(181, json(get(client, base + "/api/orbit" + args)).getAsJsonArray("points").size());
            assertFalse(json(get(client, base + "/api/passes" + args)).getAsJsonArray("passes").isEmpty());
            assertEquals(400, get(client, base + "/api/catalog?group=bad").statusCode());
            assertEquals(400, get(client, base + "/api/passes" + args + "&lat=91").statusCode());
            assertEquals(404, get(client, base + "/api/unknown").statusCode());
        }
    }

    private HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonObject json(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }
}
