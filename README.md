# Stock Screener

A small desktop app that screens stocks in two steps:

1. **Pre-filter** (BusinessQuant): P/E range, market-cap range, sector.
2. **Deep screen** (Alpha Vantage annual data): latest-year ROIC range, then per-metric growth checks.

## Run

Download `stock-screener.jar` from the [Releases](../../releases) page (needs Java 17+), then:

    java -jar stock-screener.jar

Or build it yourself: `mvn package` then run `target/stock-screener.jar`.

## API keys

Paste them into the window, or set `BUSINESSQUANT_API_KEY` / `ALPHAVANTAGE_API_KEY`
as environment variables to have them pre-filled. Keys are never stored or written to disk.
**Never commit keys to this repo.**

Pick your Alpha Vantage **Plan** in the window (Free, Premium tiers, or Custom). The app then:
- spaces calls so the per-minute limit is never exceeded (Free = one call every 12 s),
- stops before a symbol if the remaining daily calls can't finish it (a symbol uses 2-5 calls),
- stops cleanly if Alpha Vantage reports the quota is used up.

Use *Used today* if you already spent calls today; the counter resets when the app restarts.
Use *Custom* to type your own calls/min and calls/day (leave calls/day empty for no daily cap).
Plan numbers are in `RateLimit.java`; check alphavantage.co/premium, as tiers change.

## Metric table

One row per metric: `Metric | Years of growth | Red flag limit | Red flag size | Make-up`.
Empty cell = that check is off. Metrics: `returnOnCapitalEmployed`, `freeCashFlowYield`, `eps`, `revenue`,
or any raw income-statement field (e.g. `netIncome`).

- **Years of growth** - the newest n years must never fall year over year.
- **Red flag limit** - reject if there are n or more separate declines.
- **Red flag size** - reject if a single decline lasts more than n consecutive years.
- **Make-up** - after each decline, the metric must regain its old peak within n years (0 = off).

ROIC min/max are percentages and apply to the latest year only.
Years of growth cannot exceed Years of data.

## Notes

- `freeCashFlowYield` is approximate: Alpha Vantage has no historical market cap, so it uses the
  month-end close at fiscal year-end times shares outstanding.
- Not financial advice.
