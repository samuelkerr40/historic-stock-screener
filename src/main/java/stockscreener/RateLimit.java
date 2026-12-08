package stockscreener;

import java.util.List;

/** An Alpha Vantage plan: calls allowed per minute, and per day (null = no daily cap). */
public final class RateLimit {

    public final String name;
    public final int perMinute;
    public final Integer perDay;

    public RateLimit(String name, int perMinute, Integer perDay) {
        if (perMinute < 1) {
            throw new IllegalArgumentException("Calls per minute must be at least 1.");
        }
        if (perDay != null && perDay < 1) {
            throw new IllegalArgumentException("Calls per day must be at least 1 (or empty for unlimited).");
        }
        this.name = name;
        this.perMinute = perMinute;
        this.perDay = perDay;
    }

    /** Minimum gap between two calls so the per-minute limit is never exceeded. */
    public long minIntervalMs() {
        return (long) Math.ceil(60_000.0 / perMinute);
    }

    /** Plans from alphavantage.co/premium - check there, they change them from time to time. */
    public static final List<RateLimit> PRESETS = List.of(
            new RateLimit("Free (5/min, 25/day)", 5, 25),
            new RateLimit("Premium 75/min", 75, null),
            new RateLimit("Premium 150/min", 150, null),
            new RateLimit("Premium 300/min", 300, null),
            new RateLimit("Premium 600/min", 600, null),
            new RateLimit("Premium 1200/min", 1200, null));

    @Override
    public String toString() {
        return name;
    }
}
