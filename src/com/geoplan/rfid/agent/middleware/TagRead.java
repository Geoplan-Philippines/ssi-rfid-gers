package com.geoplan.rfid.agent.middleware;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * First-seen metadata for one unique EPC in a scan session.
 *
 * {@code antennaPort} is null when the reader reported 0 (not included) or no port.
 */
public record TagRead(String epc, String readerId, Integer antennaPort, Instant seenAt) {

    private static final DateTimeFormatter ISO_UTC_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    public TagRead {
        Objects.requireNonNull(epc, "epc");
        readerId = normalizeReaderId(readerId);
        if (antennaPort != null && antennaPort <= 0) {
            antennaPort = null;
        }
        seenAt = seenAt == null ? Instant.now() : seenAt;
    }

    public static TagRead of(String epc, String readerId, int antennaPort, Instant seenAt) {
        Integer normalizedPort = antennaPort > 0 ? antennaPort : null;
        return new TagRead(epc, readerId, normalizedPort, seenAt);
    }

    public TagRead withAntennaPort(int newAntennaPort) {
        return new TagRead(epc, readerId, newAntennaPort > 0 ? newAntennaPort : null, seenAt);
    }

    public String seenAtIso() {
        return ISO_UTC_MILLIS.format(seenAt);
    }

    private static String normalizeReaderId(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
