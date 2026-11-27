package com.camnvr.app.proto;

import java.util.*;

/** Decides when to record, based only on the camera's own motion events. */
public class MotionState {
    public static class Event {
        public final String key;
        public final boolean active;
        public Event(String key, boolean active) { this.key = key; this.active = active; }
    }

    /** Some cameras never send "motion ended"; an unrefreshed "active" expires after this. */
    static final long STALE_MS = 120_000;

    private final long postRollMs;
    private final Map<String, Long> active = new HashMap<>();
    private long recordUntil = Long.MIN_VALUE;

    public MotionState(long postRollMs) { this.postRollMs = postRollMs; }

    public synchronized void onEvent(Event e, long nowMs) {
        if (e.active) {
            active.put(e.key, nowMs);
            recordUntil = Math.max(recordUntil, nowMs + postRollMs);
        } else if (active.remove(e.key) != null) {
            recordUntil = Math.max(recordUntil, nowMs + postRollMs);
        }
    }

    public synchronized boolean shouldRecord(long nowMs) {
        Iterator<Long> it = active.values().iterator();
        while (it.hasNext()) {
            long since = it.next();
            if (nowMs - since > STALE_MS) it.remove();
        }
        if (!active.isEmpty()) recordUntil = Math.max(recordUntil, nowMs + postRollMs);
        return nowMs < recordUntil;
    }

    /** Called when the event link drops, so an old "active" cannot keep recording. */
    public synchronized void clearActive() { active.clear(); }
}
