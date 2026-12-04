package com.geoplan.rfid.agent.scan;

import com.geoplan.rfid.agent.middleware.TagRead;
import com.geoplan.rfid.agent.util.Log;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One middleware scan session. Holds the EPCs seen so far and the batch that is
 * still waiting to be pushed.
 *
 * The middleware dedupes server side as well. The set here exists so the agent
 * does not resend the same EPC on every inventory tick. First read wins; the
 * only exception is upgrading a pending entry whose antenna port was 0 (unknown)
 * to a real port (>= 1) before that EPC has been drained/posted.
 */
public final class ScanSession {

    /** Serialises flushes so a background flush and a stop flush cannot interleave. */
    final Object flushLock = new Object();

    private final Object queueLock = new Object();
    private final String sessionId;
    private final String readerId;

    private final Set<String> seen = new HashSet<>();
    private final LinkedHashMap<String, TagRead> pending = new LinkedHashMap<>();

    private final AtomicLong sentCount = new AtomicLong();
    private final AtomicLong droppedCount = new AtomicLong();
    private final AtomicLong overflowCount = new AtomicLong();

    private volatile boolean accepting = true;

    ScanSession(String sessionId, String readerId) {
        this.sessionId = sessionId;
        this.readerId = readerId;
    }

    public String sessionId() {
        return sessionId;
    }

    void stopAccepting() {
        synchronized (queueLock) {
            accepting = false;
        }
    }

    /**
     * Queues an EPC the first time it is seen. Returns true when it was new.
     * If the EPC was already seen with port 0 (null) and is still pending
     * (not yet drained/posted), a later read with port >= 1 upgrades the pending
     * entry's antennaPort in place while preserving first-seen time.
     */
    boolean offer(String epc, int antennaPort, Instant seenAt, int maxPending) {
        TagRead candidate = TagRead.of(epc, readerId, antennaPort, seenAt);

        synchronized (queueLock) {
            if (!accepting) {
                return false;
            }

            if (seen.contains(epc)) {
                if (candidate.antennaPort() != null) {
                    TagRead existing = pending.get(epc);
                    if (existing != null && existing.antennaPort() == null) {
                        pending.put(epc, existing.withAntennaPort(candidate.antennaPort()));
                    }
                }
                return false;
            }

            seen.add(epc);

            if (pending.size() >= maxPending) {
                long overflows = overflowCount.incrementAndGet();

                if (overflows == 1 || overflows % 1000 == 0) {
                    Log.warn("Pending EPC queue is full for session " + sessionId
                            + " (" + maxPending + "). Dropped " + overflows + " reads so far."
                            + " Is the middleware reachable?");
                }

                return false;
            }

            pending.put(epc, candidate);
            return true;
        }
    }

    List<TagRead> drain(int max) {
        synchronized (queueLock) {
            if (pending.isEmpty() || max <= 0) {
                return List.of();
            }

            List<TagRead> batch = new ArrayList<>(Math.min(max, pending.size()));
            Iterator<Map.Entry<String, TagRead>> iterator = pending.entrySet().iterator();

            while (iterator.hasNext() && batch.size() < max) {
                batch.add(iterator.next().getValue());
                iterator.remove();
            }

            return batch;
        }
    }

    void requeue(List<TagRead> reads) {
        synchronized (queueLock) {
            for (TagRead read : reads) {
                pending.putIfAbsent(read.epc(), read);
            }
        }
    }

    void recordSent(int count) {
        sentCount.addAndGet(count);
    }

    void recordDropped(int count) {
        droppedCount.addAndGet(count);
    }

    public int pending() {
        synchronized (queueLock) {
            return pending.size();
        }
    }

    public long unique() {
        synchronized (queueLock) {
            return seen.size();
        }
    }

    public long sent() {
        return sentCount.get();
    }

    public long dropped() {
        return droppedCount.get();
    }

    public String summary() {
        return "session " + sessionId
                + " | unique=" + unique()
                + " | sent=" + sent()
                + " | pending=" + pending()
                + " | dropped=" + dropped();
    }
}
