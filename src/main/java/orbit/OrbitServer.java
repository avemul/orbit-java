package orbit;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.orekit.errors.OrekitException;

/** Java HTTP backend: returns JSON and serves the CesiumJS dashboard. */
public class OrbitServer implements AutoCloseable {
    private final SatelliteCatalog catalog;
    private final HttpServer server;
    private final ExecutorService executor;
    private final Gson gson = new Gson();

    public OrbitServer(String host, int port, SatelliteCatalog catalog) throws IOException {
        this.catalog = catalog;
        server = HttpServer.create(new InetSocketAddress(host, port), 64);
        executor = Executors.newFixedThreadPool(6);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestMethod().equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET");
                respondJson(exchange, 405, Map.of("error", "Only GET is supported"));
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/api/")) {
                handleApi(exchange, path);
            } else {
                serveStatic(exchange, path);
            }
        } catch (IllegalArgumentException | DateTimeParseException error) {
            respondJson(exchange, 400, Map.of("error", message(error)));
        } catch (OrekitException error) {
            respondJson(exchange, 422, Map.of("error", "Orbital propagation failed: " + message(error)));
        } catch (IllegalStateException error) {
            respondJson(exchange, 503, Map.of("error", message(error)));
        } catch (RuntimeException unexpected) {
            unexpected.printStackTrace();
            respondJson(exchange, 500, Map.of("error", "Unexpected server error"));
        } finally {
            exchange.close();
        }
    }

    private String message(Exception error) {
        return error.getMessage() == null ? "Invalid request" : error.getMessage();
    }

    private Map<String, String> query(String raw) {
        Map<String, String> result = new HashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                String[] sides = pair.split("=", 2);
                result.put(URLDecoder.decode(sides[0], StandardCharsets.UTF_8),
                        sides.length == 2 ? URLDecoder.decode(sides[1], StandardCharsets.UTF_8) : "");
            }
        }
        return result;
    }

    private Instant requestedTime(Map<String, String> query, SatelliteCatalog.Catalog data) {
        Instant reference = Instant.parse((String) data.meta().get("reference_time"));
        Instant time = Instant.parse(query.getOrDefault("time", reference.toString()));
        if (Duration.between(reference, time).abs().compareTo(Duration.ofDays(3)) > 0) {
            throw new IllegalArgumentException("Choose a time within three days of the catalog reference");
        }
        return time;
    }

    private Satellite selected(Map<String, String> query, SatelliteCatalog.Catalog data) {
        Satellite satellite = data.satellites().get(query.getOrDefault("id", "25544"));
        if (satellite == null) {
            throw new IllegalArgumentException("Satellite not in selected catalog");
        }
        return satellite;
    }

    private void handleApi(HttpExchange exchange, String path) throws IOException {
        // Avoid a catalog fetch for a health check or unknown endpoint.
        if (path.equals("/api/health")) {
            respondJson(exchange, 200, Map.of("status", "ok", "backend", "Java"));
            return;
        }
        if (!List.of("/api/catalog", "/api/positions", "/api/orbit", "/api/passes").contains(path)) {
            respondJson(exchange, 404, Map.of("error", "Unknown API endpoint"));
            return;
        }
        Map<String, String> args = query(exchange.getRequestURI().getRawQuery());
        SatelliteCatalog.Catalog data = catalog.get(args.getOrDefault("group", "stations"));
        if (path.equals("/api/catalog")) {
            List<Map<String, Object>> summaries = new ArrayList<>();
            for (Satellite satellite : data.satellites().values()) {
                summaries.add(satellite.summary());
            }
            respondJson(exchange, 200, Map.of("meta", data.meta(), "groups", SatelliteCatalog.GROUPS,
                    "satellites", summaries));
            return;
        }

        Instant time = requestedTime(args, data);
        if (path.equals("/api/positions")) {
            List<OrbitMath.Position> positions = new ArrayList<>();
            for (Satellite satellite : data.satellites().values()) {
                try {
                    positions.add(OrbitMath.position(satellite, time));
                } catch (IllegalArgumentException | OrekitException invalid) {
                    // A single invalid element set may be omitted.
                }
            }
            respondJson(exchange, 200, Map.of("time", time.toString(), "positions", positions,
                    "omitted", data.satellites().size() - positions.size(), "meta", data.meta()));
        } else if (path.equals("/api/orbit")) {
            Satellite satellite = selected(args, data);
            respondJson(exchange, 200, Map.of("time", time.toString(), "minutes", 90,
                    "points", OrbitMath.trajectory(satellite, time), "satellite", satellite.summary()));
        } else {
            Satellite satellite = selected(args, data);
            double lat = Double.parseDouble(args.getOrDefault("lat", "47.6062"));
            double lon = Double.parseDouble(args.getOrDefault("lon", "-122.3321"));
            if (!Double.isFinite(lat) || !Double.isFinite(lon) ||
                    Math.abs(lat) > 90 || Math.abs(lon) > 180) {
                throw new IllegalArgumentException("Latitude must be -90 to 90; longitude -180 to 180");
            }
            respondJson(exchange, 200, Map.of("time", time.toString(), "hours", 24,
                    "minimum_elevation", 10, "lat", lat, "lon", lon,
                    "passes", OrbitMath.predictPasses(satellite, time, lat, lon)));
        }
    }

    private void serveStatic(HttpExchange exchange, String path) throws IOException {
        Map<String, String> files = Map.of(
                "/", "/static/index.html", "/static/index.html", "/static/index.html",
                "/static/style.css", "/static/style.css", "/static/app.js", "/static/app.js");
        String file = files.get(path);
        if (file == null) {
            respondJson(exchange, 404, Map.of("error", "Not found"));
            return;
        }
        try (InputStream in = getClass().getResourceAsStream(file)) {
            if (in == null) {
                respondJson(exchange, 404, Map.of("error", "Static resource missing"));
                return;
            }
            String type = file.endsWith(".html") ? "text/html" :
                    file.endsWith(".css") ? "text/css" : "application/javascript";
            respond(exchange, 200, type + "; charset=utf-8", in.readAllBytes());
        }
    }

    private void respondJson(HttpExchange exchange, int status, Object body) throws IOException {
        respond(exchange, status, "application/json; charset=utf-8",
                gson.toJson(body).getBytes(StandardCharsets.UTF_8));
    }

    private void respond(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    public static void main(String[] args) throws IOException {
        boolean offline = "1".equals(System.getenv("ORBIT_OFFLINE"));
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8000"));
        String host = System.getenv().getOrDefault("HOST", "127.0.0.1");
        OrbitServer app = new OrbitServer(host, port,
                new SatelliteCatalog(offline, Path.of(".cache")));
        Runtime.getRuntime().addShutdownHook(new Thread(app::close));
        app.start();
        System.out.println("Orbit (Java) running at http://" + host + ":" + port);
        System.out.println("Press Ctrl+C to stop.");
    }
}
