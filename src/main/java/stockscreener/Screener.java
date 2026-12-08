package stockscreener;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Screens a stock using Alpha Vantage annual data.
 *
 * Each row in param is: { metricName, yearsOfGrowth, redFlagLimit, redFlagSize, makeUp }
 *  - metricName:    "returnOnCapitalEmployed", "freeCashFlowYield", "eps", "revenue",
 *                   or any raw INCOME_STATEMENT field (e.g. "netIncome")
 *  - yearsOfGrowth: the newest n years must never fall from one year to the next
 *  - redFlagLimit:  reject if the metric has n or more separate declines
 *  - redFlagSize:   reject if any single decline lasts more than n consecutive years
 *  - makeUp:        after each decline, the metric must regain its previous peak within n years (0/null = off)
 * Any element after metricName may be null to skip that check.
 *
 * rociMin / rociMax are fractions (0.35 = 35%) and apply to the latest year's ROIC.
 *
 * The API key is passed in (nothing is hard-coded).
 *
 * API cost per symbol (free key = 25 calls/day):
 *   always:                    INCOME_STATEMENT + BALANCE_SHEET            = 2 calls
 *   + "eps":                   EARNINGS                                    = +1
 *   + "freeCashFlowYield":     CASH_FLOW + TIME_SERIES_MONTHLY             = +2
 * Extra calls are made only when a symbol survives the ROIC check and a metric needs them.
 */
public class Screener {

    /** Returned by fullScreening when a symbol does not meet the criteria. */
    public static final String FAILED = "FAILED";

    /** Thrown when Alpha Vantage answers with a rate-limit / quota message instead of data. */
    public static class ApiLimitException extends IllegalStateException {
        public ApiLimitException(String message) {
            super(message);
        }
    }

    /** Per-symbol scratch space, so nothing carries over between symbols. */
    private static class Ctx {
        final String symbol;
        final Map<String, List<JsonNode>> cache = new HashMap<>();
        JsonNode monthlyPrices;

        Ctx(String symbol) {
            this.symbol = symbol;
        }
    }

    private static final String BASE_URL = "https://www.alphavantage.co/query";

    private final int yearsInTotal;
    private final Double rociMax, rociMin;
    private final List<Object[]> param;
    private final String apiKey;
    private final HttpHandler http;
    private final long minCallIntervalMs;
    private final Integer dailyLimit;          // null = no daily cap
    private int callsMade;                     // includes calls already used today
    private long lastCall = 0;

    /**
     * @param rate             the user's Alpha Vantage plan
     * @param callsAlreadyUsed calls already spent today outside this run (counts toward the daily cap)
     */
    public Screener(String apiKey, RateLimit rate, int callsAlreadyUsed,
                    int yearsInTotal, Double rociMax, Double rociMin, List<Object[]> param) {
        this(apiKey, rate, callsAlreadyUsed, yearsInTotal, rociMax, rociMin, param, new HttpHandler());
    }

    /** Lets tests swap in a fake HTTP layer. */
    Screener(String apiKey, RateLimit rate, int callsAlreadyUsed,
             int yearsInTotal, Double rociMax, Double rociMin, List<Object[]> param, HttpHandler http) {
        this.apiKey = apiKey;
        this.minCallIntervalMs = rate.minIntervalMs();
        this.dailyLimit = rate.perDay;
        this.callsMade = Math.max(0, callsAlreadyUsed);
        this.yearsInTotal = yearsInTotal;
        this.rociMax = rociMax;
        this.rociMin = rociMin;
        this.param = param;
        this.http = http;
    }

    /** Calls left today under the plan, or null if the plan has no daily cap. */
    public Integer callsRemainingToday() {
        return dailyLimit == null ? null : Math.max(0, dailyLimit - callsMade);
    }

    /** Worst case number of API calls one symbol can use with the current metrics. */
    public int maxCallsPerSymbol() {
        int calls = 2;                         // INCOME_STATEMENT + BALANCE_SHEET
        boolean eps = false, fcf = false;
        for (Object[] metric : param) {
            if (metric != null && metric.length > 0 && metric[0] != null) {
                eps |= metric[0].toString().equals("eps");
                fcf |= metric[0].toString().equals("freeCashFlowYield");
            }
        }
        return calls + (eps ? 1 : 0) + (fcf ? 2 : 0);   // EARNINGS; CASH_FLOW + TIME_SERIES_MONTHLY
    }


    /**
     * Returns the symbol if it passes every check, or FAILED if it does not meet the criteria.
     * Throws ApiLimitException when the daily quota is used up, IllegalStateException on other API problems.
     */
    public String fullScreening(String symbol) {
        Ctx c = new Ctx(symbol);
        List<JsonNode> income = reports(c, "INCOME_STATEMENT");
        List<JsonNode> balance = reports(c, "BALANCE_SHEET");

        JsonNode latestIncome = income.get(0);
        JsonNode latestBalance = find(balance, dateOf(latestIncome));
        if (latestBalance == null) {
            return FAILED;
        }

        Double roic = roic(latestIncome, latestBalance);
        if (roic == null || (rociMax != null && roic > rociMax) || (rociMin != null && roic < rociMin)) {
            return FAILED;
        }

        for (Object[] metric : param) {
            if (metric == null || metric.length == 0 || metric[0] == null) {
                continue;
            }
            double[] v = metricSeries(c, metric[0].toString());
            if (v == null) {
                return FAILED; // a missing value in the window means the metric can't be verified
            }
            List<Decline> declines = declines(v);

            Integer growth = intAt(metric, 1);
            Integer limit = intAt(metric, 2);
            Integer size = intAt(metric, 3);
            Integer makeUp = intAt(metric, 4);

            if (growth != null && !growsFor(v, growth)) {
                return FAILED;
            }
            if (limit != null && limit > 0 && declines.size() >= limit) {
                return FAILED;
            }
            if (size != null) {
                for (Decline d : declines) {
                    if (d.length > size) {
                        return FAILED;
                    }
                }
            }
            if (makeUp != null && makeUp > 0) {
                for (Decline d : declines) {
                    if (!recovered(v, d, makeUp)) {
                        return FAILED;
                    }
                }
            }
        }
        return symbol; // ADD GROQCLIENT LATER ON
    }

    // --------------------------------------------------------------- metrics
    // Every series is aligned to the income statement's fiscal years, newest first.

    private double[] metricSeries(Ctx c, String name) {
        switch (name) {
            case "revenue":
                return rawSeries(reports(c, "INCOME_STATEMENT"), "totalRevenue");
            case "eps":
                return alignedSeries(c, "EARNINGS", "reportedEPS");
            case "returnOnCapitalEmployed":
                return roceSeries(c);
            case "freeCashFlowYield":
                return fcfYieldSeries(c);
            default:
                return rawSeries(reports(c, "INCOME_STATEMENT"), name);
        }
    }

    /** ROCE = EBIT / (total assets - current liabilities). */
    private double[] roceSeries(Ctx c) {
        List<JsonNode> income = reports(c, "INCOME_STATEMENT");
        List<JsonNode> balance = reports(c, "BALANCE_SHEET");
        double[] out = new double[income.size()];
        for (int i = 0; i < out.length; i++) {
            JsonNode inc = income.get(i);
            JsonNode bal = find(balance, dateOf(inc));
            if (bal == null) {
                return null;
            }
            Double ebit = num(inc, "operatingIncome");
            if (ebit == null) {
                ebit = num(inc, "ebit");
            }
            Double assets = num(bal, "totalAssets");
            Double currentLiabilities = num(bal, "totalCurrentLiabilities");
            if (ebit == null || assets == null || currentLiabilities == null) {
                return null;
            }
            double capitalEmployed = assets - currentLiabilities;
            if (capitalEmployed <= 0) {
                return null;
            }
            out[i] = ebit / capitalEmployed;
        }
        return out;
    }

    /** Free cash flow = operating cash flow - capex. */
    private double[] fcfSeries(Ctx c) {
        List<JsonNode> income = reports(c, "INCOME_STATEMENT");
        List<JsonNode> cashFlow = reports(c, "CASH_FLOW");
        double[] out = new double[income.size()];
        for (int i = 0; i < out.length; i++) {
            JsonNode cf = find(cashFlow, dateOf(income.get(i)));
            if (cf == null) {
                return null;
            }
            Double operating = num(cf, "operatingCashflow");
            Double capex = num(cf, "capitalExpenditures");
            if (operating == null || capex == null) {
                return null;
            }
            out[i] = operating - Math.abs(capex);
        }
        return out;
    }

    /**
     * FCF yield = FCF / market cap, where market cap = month-end close of the fiscal year-end month
     * x shares outstanding on the balance sheet. Alpha Vantage has no historical market cap,
     * so this is an approximation.
     */
    private double[] fcfYieldSeries(Ctx c) {
        double[] fcf = fcfSeries(c);
        if (fcf == null) {
            return null;
        }
        List<JsonNode> income = reports(c, "INCOME_STATEMENT");
        List<JsonNode> balance = reports(c, "BALANCE_SHEET");
        double[] out = new double[fcf.length];
        for (int i = 0; i < out.length; i++) {
            String date = dateOf(income.get(i));
            JsonNode bal = find(balance, date);
            if (bal == null) {
                return null;
            }
            Double shares = num(bal, "commonStockSharesOutstanding");
            Double price = monthlyClose(c, date);
            if (shares == null || price == null || shares <= 0 || price <= 0) {
                return null;
            }
            out[i] = fcf[i] / (price * shares);
        }
        return out;
    }

    /** One field from a report type other than the income statement, matched by fiscal date. */
    private double[] alignedSeries(Ctx c, String function, String field) {
        List<JsonNode> income = reports(c, "INCOME_STATEMENT");
        List<JsonNode> other = reports(c, function);
        double[] out = new double[income.size()];
        for (int i = 0; i < out.length; i++) {
            JsonNode r = find(other, dateOf(income.get(i)));
            if (r == null) {
                return null;
            }
            Double d = num(r, field);
            if (d == null) {
                return null;
            }
            out[i] = d;
        }
        return out;
    }

    private static double[] rawSeries(List<JsonNode> reports, String field) {
        double[] out = new double[reports.size()];
        for (int i = 0; i < out.length; i++) {
            Double d = num(reports.get(i), field);
            if (d == null) {
                return null;
            }
            out[i] = d;
        }
        return out;
    }

    /** NOPAT / (equity + debt - cash), as a fraction. Null if the inputs are missing. */
    private static Double roic(JsonNode income, JsonNode balance) {
        Double operatingIncome = num(income, "operatingIncome");
        Double pretax = num(income, "incomeBeforeTax");
        Double tax = num(income, "incomeTaxExpense");
        Double equity = num(balance, "totalShareholderEquity");
        Double cash = num(balance, "cashAndCashEquivalentsAtCarryingValue");

        Double debt = num(balance, "shortLongTermDebtTotal");
        if (debt == null) {
            Double longTerm = num(balance, "longTermDebt");
            Double shortTerm = num(balance, "currentDebt");
            if (longTerm != null || shortTerm != null) {
                debt = (longTerm == null ? 0 : longTerm) + (shortTerm == null ? 0 : shortTerm);
            }
        }

        if (operatingIncome == null || pretax == null || pretax == 0 || tax == null
                || equity == null || debt == null) {
            return null;
        }
        double taxRate = Math.min(Math.max(tax / pretax, 0), 1);
        double investedCapital = equity + debt - (cash == null ? 0 : cash);
        if (investedCapital <= 0) {
            return null;
        }
        return operatingIncome * (1 - taxRate) / investedCapital;
    }

    // ---------------------------------------------------------------- checks
    // v[0] is the newest year, v[v.length - 1] the oldest.

    /** True if none of the newest n years is lower than the year before it. */
    static boolean growsFor(double[] v, int n) {
        int limit = Math.min(n, v.length);
        for (int i = 1; i < limit; i++) {
            if (v[i] > v[i - 1]) {
                return false;
            }
        }
        return true;
    }

    static class Decline {
        final int length;     // number of consecutive year-on-year falls
        final int peakIdx;    // index of the value before the falls began (older)
        final int troughIdx;  // index of the lowest value at the end of the falls (newer)

        Decline(int length, int peakIdx, int troughIdx) {
            this.length = length;
            this.peakIdx = peakIdx;
            this.troughIdx = troughIdx;
        }
    }

    /** Finds every run of consecutive year-on-year falls. */
    static List<Decline> declines(double[] v) {
        List<Decline> out = new ArrayList<>();
        int i = 1;
        while (i < v.length) {
            if (v[i] > v[i - 1]) {            // older value higher than the newer one = a fall
                int start = i;
                while (i < v.length && v[i] > v[i - 1]) {
                    i++;
                }
                out.add(new Decline(i - start, i - 1, start - 1));
            } else {
                i++;
            }
        }
        return out;
    }

    /** True if the metric regained its old peak within n years of the trough (or there is not yet enough data to say). */
    static boolean recovered(double[] v, Decline d, int n) {
        int windowEnd = d.troughIdx - n;      // newest year we are allowed to look at
        if (windowEnd < 0) {
            return true;
        }
        for (int j = windowEnd; j < d.troughIdx; j++) {
            if (v[j] >= v[d.peakIdx]) {
                return true;
            }
        }
        return false;
    }

    // ----------------------------------------------------------- API + JSON

    private String url(String function, String symbol) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("No Alpha Vantage API key set");
        }
        return BASE_URL + "?function=" + function
                + "&symbol=" + URLEncoder.encode(symbol, StandardCharsets.UTF_8)
                + "&apikey=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
    }

    /** One API call. Quota/limit messages arrive as normal JSON, so they are detected here. */
    private JsonNode call(String function, String symbol) {
        throttle();
        JsonNode root = http.getResponse(url(function, symbol), null);
        if (root != null) {
            JsonNode message = root.has("Information") ? root.get("Information") : root.get("Note");
            if (message != null) {
                throw new ApiLimitException(message.asText());
            }
        }
        return root;
    }

    /** Enforces the plan: stops at the daily cap, and keeps calls far enough apart for the per-minute cap. */
    private synchronized void throttle() {
        if (dailyLimit != null && callsMade >= dailyLimit) {
            throw new ApiLimitException("Daily limit of " + dailyLimit + " calls reached.");
        }
        long wait = lastCall + minCallIntervalMs - System.currentTimeMillis();
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted", e);
            }
        }
        lastCall = System.currentTimeMillis();
        callsMade++;
    }

    /** Annual reports for one function, fetched once per symbol. */
    private List<JsonNode> reports(Ctx c, String function) {
        List<JsonNode> cached = c.cache.get(function);
        if (cached == null) {
            cached = fetchAnnual(function, c.symbol);
            c.cache.put(function, cached);
        }
        return cached;
    }

    /** Annual reports, newest first, trimmed to yearsInTotal. Alpha Vantage has no limit parameter. */
    private List<JsonNode> fetchAnnual(String function, String symbol) {
        JsonNode root = call(function, symbol);
        String arrayKey = function.equals("EARNINGS") ? "annualEarnings" : "annualReports";
        JsonNode annual = root == null ? null : root.get(arrayKey);
        if (annual == null || !annual.isArray() || annual.size() == 0) {
            throw new IllegalStateException("No annual data for " + symbol + " (" + function + "): " + root);
        }
        List<JsonNode> reports = new ArrayList<>();
        annual.forEach(reports::add);
        reports.sort(Comparator.comparing((JsonNode r) -> dateOf(r)).reversed());
        return reports.size() > yearsInTotal ? new ArrayList<>(reports.subList(0, yearsInTotal)) : reports;
    }

    /** Close of the month containing fiscalDate (yyyy-MM-dd). */
    private Double monthlyClose(Ctx c, String fiscalDate) {
        if (c.monthlyPrices == null) {
            JsonNode root = call("TIME_SERIES_MONTHLY", c.symbol);
            JsonNode prices = root == null ? null : root.get("Monthly Time Series");
            if (prices == null) {
                throw new IllegalStateException("No monthly prices for " + c.symbol + ": " + root);
            }
            c.monthlyPrices = prices;
        }
        String month = fiscalDate.substring(0, 7);
        Iterator<String> dates = c.monthlyPrices.fieldNames();
        while (dates.hasNext()) {
            String d = dates.next();
            if (d.startsWith(month)) {
                return num(c.monthlyPrices.get(d), "4. close");
            }
        }
        return null;
    }

    private static String dateOf(JsonNode report) {
        return report.path("fiscalDateEnding").asText();
    }

    private static JsonNode find(List<JsonNode> reports, String fiscalDateEnding) {
        for (JsonNode r : reports) {
            if (dateOf(r).equals(fiscalDateEnding)) {
                return r;
            }
        }
        return null;
    }

    /** Alpha Vantage returns every number as a string, and "None" when a value is missing. */
    private static Double num(JsonNode report, String field) {
        JsonNode v = report.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.asText();
        if (s.isEmpty() || s.equalsIgnoreCase("None")) {
            return null;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer intAt(Object[] metric, int index) {
        if (metric.length <= index || metric[index] == null) {
            return null;
        }
        return Integer.parseInt(metric[index].toString());
    }
}