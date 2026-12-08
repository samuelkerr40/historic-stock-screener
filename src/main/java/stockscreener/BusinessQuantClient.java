package stockscreener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Pre-filter: asks the BusinessQuant screener for tickers matching P/E, market cap and sector. */
public class BusinessQuantClient {

    private static final String BASE_URL = "https://data.businessquant.com/screener";

    private final String apiKey;
    private final Long marketCapMax, marketCapMin;
    private final Double peMax, peMin;
    private final String sector;
    private final HttpHandler http;
    private final ObjectMapper o = new ObjectMapper();

    /** Any filter may be null/blank to leave it off. Market cap is in dollars. */
    public BusinessQuantClient(String apiKey, Double peMax, Double peMin,
                               Long marketCapMin, Long marketCapMax, String sector) {
        this(apiKey, peMax, peMin, marketCapMin, marketCapMax, sector, new HttpHandler());
    }

    BusinessQuantClient(String apiKey, Double peMax, Double peMin,
                        Long marketCapMin, Long marketCapMax, String sector, HttpHandler http) {
        this.apiKey = apiKey;
        this.peMax = peMax;
        this.peMin = peMin;
        this.marketCapMin = marketCapMin;
        this.marketCapMax = marketCapMax;
        this.sector = (sector == null || sector.isBlank()) ? null : sector.trim();
        this.http = http;
    }

    /** True if at least one filter is set. */
    public boolean hasConditions() {
        return !getConditions().isEmpty();
    }

    String getConditions() {
        List<String> clauses = new ArrayList<>();
        if (sector != null) {
            clauses.add("\"sector\" = '" + sector.replace("'", "''") + "'");
        }
        if (marketCapMax != null) {
            clauses.add("\"Market Capitalization\" <= " + marketCapMax);
        }
        if (marketCapMin != null) {
            clauses.add("\"Market Capitalization\" >= " + marketCapMin);
        }
        if (peMax != null) {
            clauses.add("\"Price to Earnings\" <= " + peMax);
        }
        if (peMin != null) {
            clauses.add("\"Price to Earnings\" >= " + peMin);
        }
        return String.join(" AND ", clauses);
    }

    private String getUrl() {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("No BusinessQuant API key set");
        }
        return BASE_URL + "?page=1&limit=10000&api_key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
    }

    private String getRequestBody() {
        try {
            var body = o.createObjectNode();
            body.put("conditions", getConditions());
            var preferredColumns = body.putArray("preferred_columns");
            preferredColumns.add("Price to Earnings");
            preferredColumns.add("Market Capitalization");
            preferredColumns.add("sector");
            return o.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public List<String> getTickers() {
        List<String> tickers = new ArrayList<>();
        JsonNode root = http.getResponse(getUrl(), getRequestBody());
        JsonNode data = root == null ? null : root.get("data");
        if (data == null || !data.isArray()) {
            throw new IllegalStateException("Unexpected BusinessQuant response: " + root);
        }
        for (JsonNode stock : data) {
            JsonNode ticker = stock.get("ticker");
            if (ticker != null && !ticker.asText().isBlank()) {
                tickers.add(ticker.asText());
            }
        }
        return tickers;
    }
}
