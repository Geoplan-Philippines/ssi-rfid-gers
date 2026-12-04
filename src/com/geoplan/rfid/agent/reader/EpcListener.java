package com.geoplan.rfid.agent.reader;

import java.time.Instant;

/**
 * Receives every EPC the reader reports, already normalised to uppercase hex,
 * along with its 1-based antenna port (0 if unknown / not returned) and UTC capture time.
 */
@FunctionalInterface
public interface EpcListener {
    void onEpc(String epc, int antennaPort, Instant seenAt);

    default void onEpc(String epc, int antennaPort) {
        onEpc(epc, antennaPort, Instant.now());
    }
}
