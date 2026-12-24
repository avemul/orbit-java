package orbit;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.orekit.time.AbsoluteDate;
import org.orekit.time.DateComponents;
import org.orekit.time.OffsetModel;
import org.orekit.time.TimeScalesFactory;
import org.orekit.time.UTCScale;

/**
 * Common UTC conversion. Orekit needs leap-second offsets to interpret TLE epochs.
 * The bundled IANA table is a public data file, not a live Earth orientation feed.
 */
public final class OrbitalTime {
    private static final UTCScale UTC = loadUtc();

    private OrbitalTime() { }

    private static UTCScale loadUtc() {
        TimeScalesFactory.addUTCTAIOffsetsLoader(OrbitalTime::readOffsets);
        return TimeScalesFactory.getUTC();
    }

    private static List<OffsetModel> readOffsets() {
        List<OffsetModel> offsets = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                OrbitalTime.class.getResourceAsStream("/data/leap-seconds.list"),
                StandardCharsets.US_ASCII))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String data = line.split("#", 2)[0].trim();
                if (data.isEmpty()) {
                    continue;
                }
                String[] fields = data.split("\\s+");
                long unixSeconds = Long.parseLong(fields[0]) - 2_208_988_800L;
                LocalDate date = Instant.ofEpochSecond(unixSeconds).atOffset(ZoneOffset.UTC).toLocalDate();
                offsets.add(new OffsetModel(new DateComponents(date.getYear(),
                        date.getMonthValue(), date.getDayOfMonth()), Integer.parseInt(fields[1])));
            }
        } catch (Exception e) {
            throw new IllegalStateException("Unable to load the leap-second table", e);
        }
        if (offsets.isEmpty()) {
            throw new IllegalStateException("Leap-second table is empty");
        }
        return offsets;
    }

    public static UTCScale utc() {
        return UTC;
    }

    public static AbsoluteDate absolute(Instant instant) {
        return new AbsoluteDate(instant.toString(), UTC);
    }
}
