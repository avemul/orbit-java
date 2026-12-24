package orbit;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Retrieves and parses CelesTrak TLEs. A group is fetched at most every two hours.
 * An archived snapshot is used when the source is unavailable.
 */
public class SatelliteCatalog {
    public static final Map<String, String> GROUPS = Map.of(
            "stations", "Space stations", "science", "Science satellites",
            "weather", "Weather satellites", "gps-ops", "GPS constellation");

    private static final Duration REFRESH_INTERVAL = Duration.ofHours(2);
    private static final Duration STALE_INTERVAL = Duration.ofHours(24);
    private static final Gson JSON = new Gson();

    private final Map<String, Snapshot> memory = new HashMap<>();
    private final Map<String, Instant> lastAttempt = new HashMap<>();
    private final Map<String, Boolean> failed = new HashMap<>();
    private final boolean offline;
    private final Path cacheDirectory;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    public SatelliteCatalog(boolean offline, Path cacheDirectory) {
        this.offline = offline;
        this.cacheDirectory = cacheDirectory;
    }

    private record Snapshot(Instant fetchedAt, String source, String tle,
                            Map<String, Satellite> satellites) { }

    public record Catalog(Map<String, Satellite> satellites, Map<String, Object> meta) { }

    public static Map<String, Satellite> parseTles(String raw) {
        List<String> lines = new ArrayList<>();
        for (String line : raw.split("\\R")) {
            if (!line.isBlank()) {
                lines.add(line.strip());
            }
        }
        Map<String, Satellite> result = new LinkedHashMap<>();
        for (int i = 1; i + 1 < lines.size(); i++) {
            String one = lines.get(i);
            String two = lines.get(i + 1);
            if (!one.startsWith("1 ") || !two.startsWith("2 ") ||
                    one.length() < 69 || two.length() < 69 ||
                    !one.substring(2, 7).equals(two.substring(2, 7))) {
                continue;
            }
            String name = lines.get(i - 1);
            if (name.startsWith("0 ")) {
                name = name.substring(2).strip();
            }
            try {
                Satellite satellite = new Satellite(name, one, two);
                result.put(satellite.getId(), satellite);
            } catch (RuntimeException invalidElements) {
                // A malformed or unsupported entry should not discard the entire catalog.
            }
        }
        if (result.isEmpty()) {
            throw new IllegalArgumentException("No usable TLEs were returned");
        }
        return Collections.unmodifiableMap(result);
    }

    private Snapshot fromJson(String text) {
        JsonObject root = JsonParser.parseString(text).getAsJsonObject();
        Instant fetched = Instant.parse(root.get("fetched_at").getAsString());
        String source = root.get("source").getAsString();
        String raw = root.get("tle").getAsString();
        return new Snapshot(fetched, source, raw, parseTles(raw));
    }

    private Snapshot loadSnapshot(String group) {
        if (!offline) {
            try {
                return fromJson(Files.readString(cacheDirectory.resolve(group + ".json")));
            } catch (RuntimeException | IOException ignored) {
                // Fall back to the bundled snapshot.
            }
        }
        try (InputStream input = getClass().getResourceAsStream("/data/" + group + ".json")) {
            if (input == null) {
                return null;
            }
            return fromJson(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (RuntimeException | IOException ignored) {
            return null;
        }
    }

    private Snapshot download(String group, Instant now) throws IOException, InterruptedException {
        String url = "https://celestrak.org/NORAD/elements/gp.php?GROUP=" + group + "&FORMAT=TLE";
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent", "OrbitEducationalTracker/2.0")
                .header("Accept-Encoding", "gzip")
                .GET().build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("CelesTrak returned HTTP " + response.statusCode());
            }
            InputStream decoded = response.headers().firstValue("Content-Encoding")
                    .orElse("").equalsIgnoreCase("gzip") ? new GZIPInputStream(body) : body;
            byte[] bytes = decoded.readNBytes(2_000_001);
            if (bytes.length > 2_000_000) {
                throw new IOException("Catalog exceeds expected size");
            }
            String raw = new String(bytes, StandardCharsets.US_ASCII);
            return new Snapshot(now, url, raw, parseTles(raw));
        }
    }

    private void persist(String group, Snapshot snapshot) {
        try {
            Files.createDirectories(cacheDirectory);
            Path temporary = cacheDirectory.resolve(group + ".tmp");
            Files.writeString(temporary, JSON.toJson(Map.of(
                    "fetched_at", snapshot.fetchedAt().toString(),
                    "source", snapshot.source(), "tle", snapshot.tle())));
            Files.move(temporary, cacheDirectory.resolve(group + ".json"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // A read-only deployment can still use the in-memory cache.
        }
    }

    private boolean old(Instant timestamp, Instant now, Duration age) {
        return Duration.between(timestamp, now).compareTo(age) >= 0;
    }

    public synchronized Catalog get(String group) {
        if (!GROUPS.containsKey(group)) {
            throw new IllegalArgumentException("Unknown satellite group");
        }
        Instant now = Instant.now();
        if (!memory.containsKey(group)) {
            memory.put(group, loadSnapshot(group));
        }
        Snapshot current = memory.get(group);
        boolean due = current == null || old(current.fetchedAt(), now, REFRESH_INTERVAL);
        boolean attemptedRecently = lastAttempt.containsKey(group) &&
                !old(lastAttempt.get(group), now, REFRESH_INTERVAL);
        if (!offline && due && !attemptedRecently) {
            lastAttempt.put(group, now);
            try {
                current = download(group, now);
                memory.put(group, current);
                failed.put(group, false);
                persist(group, current);
            } catch (IOException | RuntimeException error) {
                failed.put(group, true);
                System.err.println("Catalog refresh failed: " + error.getMessage());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failed.put(group, true);
            }
        }
        if (current == null) {
            throw new IllegalStateException("No catalog available. Check your internet connection.");
        }
        boolean historical = offline || old(current.fetchedAt(), now, STALE_INTERVAL);
        boolean cached = old(current.fetchedAt(), now, REFRESH_INTERVAL) ||
                failed.getOrDefault(group, false);
        String mode = historical ? "historical" : cached ? "cached" : "recent";
        String message = historical ? "Archived data — simulated at snapshot time." :
                cached ? "Using cached orbital elements; calculated positions, not telemetry." :
                "Public orbital elements; calculated positions, not telemetry.";
        Map<String, Object> meta = Map.of(
                "group", group, "group_name", GROUPS.get(group),
                "count", current.satellites().size(),
                "fetched_at", current.fetchedAt().toString(), "source", current.source(),
                "mode", mode, "reference_time", (historical ? current.fetchedAt() : now).toString(),
                "message", message);
        return new Catalog(current.satellites(), meta);
    }
}
