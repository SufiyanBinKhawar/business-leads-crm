package com.blms.integration.source;

import com.blms.domain.IdealCustomerProfile;
import com.blms.dto.LeadData;
import com.blms.exception.IntegrationException;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * HunterLeadSource realizes LeadSource (UC05), +icp 1 IdealCustomerProfile. Added by CONFLICTS.md I-004 as a
 * second B2B provider next to B2BApiLeadSource (Apollo), because Apollo blocks its API on free and trial plans.
 * Created by LeadIngestionController with (apiKey, icp) when only hunter.apiKey is configured - SD05 step 4.
 * GoF Adapter: turns the Hunter.io REST/JSON API into the LeadSource interface (java.net.http + Gson, D1).
 * Two calls (hunter.io/api-documentation/v2, read 2026-11-29):
 * {@code POST /v2/discover} finds companies whose keywords match the ICP target industry (free, 0 credits), then
 * {@code GET /v2/domain-search} per company returns a person with email, name, position and phone (1 credit per
 * email found). A run is capped at MAX_COMPANIES x CONTACTS_PER_COMPANY = 10 credits (free plan: 50 a month).
 * One contact per company because duplicates are detected by email domain (gap G11).
 * I-009: Hunter's free plan returns only page 1 of /discover, so the same companies always come first. We ask for
 * DISCOVER_LIMIT = 100 companies (free) and skip those already in the CRM ({@code knownDomain}) BEFORE spending a
 * credit, so every run looks up the next new companies.
 */
public class HunterLeadSource implements LeadSource {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    private static final long RETRY_PAUSE_SECONDS = 2;
    private static final int DISCOVER_LIMIT = 100;
    private static final int MAX_COMPANIES = 10;
    private static final int CONTACTS_PER_COMPANY = 1;

    private final String apiKey;
    private final String endpoint;
    private final IdealCustomerProfile icp;
    /** I-009: true when a company domain is already in the CRM (LeadImportService.isKnownDomain); no credit spent. */
    private final Predicate<String> knownDomain;

    public HunterLeadSource(String apiKey, IdealCustomerProfile icp) {
        this(apiKey, icp, domain -> false);
    }

    public HunterLeadSource(String apiKey, IdealCustomerProfile icp, Predicate<String> knownDomain) {
        this(apiKey, "https://api.hunter.io/v2", icp, knownDomain);
    }

    public HunterLeadSource(String apiKey, String endpoint, IdealCustomerProfile icp) {
        this(apiKey, endpoint, icp, domain -> false);
    }

    public HunterLeadSource(String apiKey, String endpoint, IdealCustomerProfile icp, Predicate<String> knownDomain) {
        this.apiKey = apiKey;
        this.endpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.icp = icp;
        this.knownDomain = knownDomain == null ? domain -> false : knownDomain;
    }

    /**
     * SD05 steps 10-15 (I-004): POST /discover(ICP industry) -> companies -> GET /domain-search per company
     * -> List&lt;LeadData&gt;. UC05 extensions as for Apollo: rate limit -> pause and retry once, then
     * IntegrationException; timeout / no network -> IntegrationException asking to check the internet connection.
     * D3 special requirement: missing contact fields become null (the row is then reported invalid, never a crash).
     */
    @Override
    public List<LeadData> fetchLeads() {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IntegrationException("The Hunter API key is missing - set hunter.apiKey");
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        String industry = icp.getTargetIndustry() == null ? "" : icp.getTargetIndustry().trim();

        JsonObject filters = new JsonObject();                                  // SD05 steps 11-12
        JsonObject keywords = new JsonObject();
        JsonArray include = new JsonArray();
        include.add(industry);
        keywords.add("include", include);
        keywords.addProperty("match", "any");
        filters.add("keywords", keywords);
        filters.addProperty("limit", DISCOVER_LIMIT);                           // I-009: page 1 holds up to 100
        JsonObject found = call(http, HttpRequest.newBuilder(URI.create(endpoint + "/discover"))
                .POST(HttpRequest.BodyPublishers.ofString(filters.toString())));   // SD05 steps 13-14

        List<LeadData> rows = new ArrayList<>();
        for (JsonObject company : objects(found, "data")) {                     // SD05 step 15
            if (rows.size() == MAX_COMPANIES) {                                 // credit cap: 10 lookups per run
                break;
            }
            String domain = text(company, "domain");
            if (domain == null || knownDomain.test(domain.toLowerCase(Locale.ROOT))) {
                continue;                                                       // I-009: in the CRM - no credit
            }
            String query = "domain=" + URLEncoder.encode(domain, StandardCharsets.UTF_8)
                    + "&limit=" + CONTACTS_PER_COMPANY + "&type=personal";
            JsonObject result = call(http, HttpRequest.newBuilder(URI.create(endpoint + "/domain-search?" + query))
                    .GET());
            JsonObject data = object(result, "data");
            String companyName = data == null ? null : text(data, "organization");
            if (companyName == null) {
                companyName = text(company, "organization");
            }
            String companyIndustry = data == null ? null : text(data, "industry");
            List<JsonObject> people = data == null ? List.of() : objects(data, "emails");
            if (people.isEmpty()) {
                rows.add(new LeadData(companyName, null, null, null, industryOr(companyIndustry), null, null));
            } else {
                rows.add(toLeadData(people.get(0), companyName, companyIndustry));
            }
        }
        return rows;
    }

    public String getEndpoint() { return endpoint; }
    public IdealCustomerProfile getIcp() { return icp; }

    // ------------------------------------------------------------------ private helpers

    /** Sends the request + UC05 extensions in Hunter's own codes -> parsed JSON object. */
    private JsonObject call(HttpClient http, HttpRequest.Builder request) {
        HttpRequest req = request.timeout(REQUEST_TIMEOUT)
                .header("X-API-KEY", apiKey)                    // never in the URL, so it never reaches a log
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .build();
        HttpResponse<String> response = send(http, req);
        if (response.statusCode() == 403) {                      // Hunter: 403 = rate limit
            pause();                                             // UC05: "pauses the operation"
            response = send(http, req);
            if (response.statusCode() == 403) {
                throw new IntegrationException(
                        "API rate limit exceeded (HTTP 403) - discovery paused, please try again in a few minutes");
            }
        }
        int status = response.statusCode();
        if (status == 401) {
            throw new IntegrationException("The B2B API rejected the API key (HTTP 401) - check hunter.apiKey");
        }
        if (status == 429) {                                     // Hunter: 429 = usage limit
            throw new IntegrationException("Hunter usage limit reached (HTTP 429) - this month's free credits are "
                    + "used up");
        }
        if (status < 200 || status >= 300) {
            String detail = errorDetail(response.body());
            throw new IntegrationException("The B2B API returned an error (HTTP " + status + ")"
                    + (detail == null ? "" : " - " + detail));
        }
        try {
            JsonElement root = JsonParser.parseString(response.body() == null ? "" : response.body());
            if (!root.isJsonObject()) {
                throw new IntegrationException("Unexpected response from the B2B API");
            }
            return root.getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            throw new IntegrationException("Unexpected response from the B2B API", e);
        }
    }

    private static HttpResponse<String> send(HttpClient http, HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new IntegrationException("Network timeout - check your internet connection (the fetch was aborted)", e);
        } catch (IOException e) {
            throw new IntegrationException("Cannot reach the B2B API - check your internet connection", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IntegrationException("Lead discovery was cancelled", e);
        }
    }

    private static void pause() {
        try {
            Thread.sleep(Duration.ofSeconds(RETRY_PAUSE_SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IntegrationException("Lead discovery was cancelled", e);
        }
    }

    /** Hunter errors look like {"errors":[{"id":..,"code":..,"details":".."}]}; returns the first details text. */
    private static String errorDetail(String body) {
        try {
            JsonElement root = JsonParser.parseString(body == null ? "" : body);
            if (root.isJsonObject()) {
                List<JsonObject> errors = objects(root.getAsJsonObject(), "errors");
                if (!errors.isEmpty()) {
                    return text(errors.get(0), "details");
                }
            }
        } catch (JsonParseException | IllegalStateException e) {
            // not JSON - the status code alone is reported
        }
        return null;
    }

    /** Null-safe Hunter email entry -> LeadData. */
    private LeadData toLeadData(JsonObject p, String company, String companyIndustry) {
        String first = text(p, "first_name");
        String last = text(p, "last_name");
        String name = first == null && last == null ? null
                : ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();
        String email = text(p, "value");
        if (email != null && !email.contains("@")) {
            email = null;
        }
        return new LeadData(company, name, email, text(p, "position"), industryOr(companyIndustry),
                text(p, "phone_number"), null);
    }

    private String industryOr(String industry) {
        return industry == null ? icp.getTargetIndustry() : industry;
    }

    private static List<JsonObject> objects(JsonObject o, String key) {
        List<JsonObject> out = new ArrayList<>();
        JsonElement v = o.get(key);
        if (v != null && v.isJsonArray()) {
            for (JsonElement el : v.getAsJsonArray()) {
                if (el != null && el.isJsonObject()) {
                    out.add(el.getAsJsonObject());
                }
            }
        }
        return out;
    }

    private static String text(JsonObject o, String key) {
        JsonElement v = o.get(key);
        if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) {
            return null;
        }
        String s = v.getAsString().trim();
        return s.isEmpty() ? null : s;
    }

    private static JsonObject object(JsonObject o, String key) {
        JsonElement v = o.get(key);
        return v != null && v.isJsonObject() ? v.getAsJsonObject() : null;
    }
}
