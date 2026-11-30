package com.blms.integration.source;

import com.blms.domain.IdealCustomerProfile;
import com.blms.dto.LeadData;
import com.blms.exception.IntegrationException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UC05 / SD05 steps 10-15 with the Hunter adapter (CONFLICTS.md I-004) against a local HTTP server shaped like
 * Hunter's API v2 (Discover + Domain Search) - no internet, no credits.
 */
class HunterLeadSourceTest {

    private final IdealCustomerProfile icp = new IdealCustomerProfile("Fintech", "Payments consulting");
    private HttpServer server;
    private final AtomicInteger discoverHits = new AtomicInteger();
    private final AtomicInteger searchHits = new AtomicInteger();
    private final AtomicReference<String> discoverMethod = new AtomicReference<>();
    private final AtomicReference<String> discoverBody = new AtomicReference<>();
    private final AtomicReference<String> discoverKey = new AtomicReference<>();
    private final AtomicReference<String> discoverQuery = new AtomicReference<>();
    private final List<String> searchQueries = new CopyOnWriteArrayList<>();

    /** Starts the fake Hunter; domain-search answers come from the map (by domain), else an empty result. */
    private String serve(int discoverStatus, String discoverResponse, int searchStatus,
                         Map<String, String> searchByDomain) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/discover", ex -> {
            discoverHits.incrementAndGet();
            discoverMethod.set(ex.getRequestMethod());
            discoverKey.set(ex.getRequestHeaders().getFirst("X-API-KEY"));
            discoverQuery.set(ex.getRequestURI().getRawQuery());
            discoverBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(ex, discoverStatus, discoverResponse);
        });
        server.createContext("/v2/domain-search", ex -> {
            searchHits.incrementAndGet();
            String q = ex.getRequestURI().getRawQuery();
            searchQueries.add(q);
            String domain = q.replaceAll(".*domain=([^&]*).*", "$1");
            reply(ex, searchStatus, searchByDomain.getOrDefault(domain, "{\"data\":{\"emails\":[]}}"));
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v2";
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static String discover(String... domains) {
        StringBuilder data = new StringBuilder();
        for (int i = 0; i < domains.length; i++) {
            data.append(i == 0 ? "" : ",").append("{\"domain\":\"").append(domains[i])
                    .append("\",\"organization\":\"Org ").append(i).append("\"}");
        }
        return "{\"data\":[" + data + "],\"meta\":{\"results\":" + domains.length + "}}";
    }

    @Test
    void discoversCompaniesThenFindsOnePersonEachNullSafely() throws IOException {
        String url = serve(200, discover("acme.example", "blue.example", "quiet.example"), 200, Map.of(
                "acme.example", """
                        {"data":{"domain":"acme.example","organization":"Acme","emails":[
                          {"value":"sara@acme.example","first_name":"Sara","last_name":"Malik","position":"CTO",
                           "phone_number":"+92 300","confidence":97}]}}""",
                "blue.example", """
                        {"data":{"organization":"Blue Lake","emails":[{"value":"info@blue.example"}]}}"""));
        List<LeadData> rows = new HunterLeadSource("key-123", url, icp).fetchLeads();

        assertEquals("POST", discoverMethod.get());
        assertEquals("key-123", discoverKey.get());                  // header, not URL
        assertNull(discoverQuery.get());
        assertTrue(discoverBody.get().contains("\"include\":[\"Fintech\"]"));
        assertTrue(discoverBody.get().contains("\"limit\":100"));    // I-009: all of page 1 (free)
        assertEquals(3, searchHits.get());
        assertEquals("domain=acme.example&limit=1&type=personal", searchQueries.get(0));
        searchQueries.forEach(q -> assertFalse(q.contains("key-123")));

        assertEquals(3, rows.size());
        LeadData sara = rows.get(0);
        assertEquals("Acme", sara.companyName());
        assertEquals("Sara Malik", sara.contactName());
        assertEquals("sara@acme.example", sara.email());
        assertEquals("CTO", sara.jobRole());
        assertEquals("+92 300", sara.phone());
        assertEquals("Fintech", sara.industry());                    // Hunter gives no industry -> ICP industry
        assertTrue(sara.isValid());
        assertNull(rows.get(1).contactName());                       // no name -> reported invalid, no crash
        assertFalse(rows.get(1).isValid());
        assertEquals("Org 2", rows.get(2).companyName());            // no emails found -> company only, invalid
        assertNull(rows.get(2).email());
        assertFalse(rows.get(2).isValid());
    }

    @Test
    void noCompaniesMeansNoDomainSearchAndAtMostTenCompaniesAreSearched() throws IOException {
        String url = serve(200, "{\"data\":[],\"meta\":{\"results\":0}}", 200, Map.of());
        assertTrue(new HunterLeadSource("key", url, icp).fetchLeads().isEmpty());
        assertEquals(0, searchHits.get());
        server.stop(0);

        searchHits.set(0);
        String[] twelve = new String[12];
        for (int i = 0; i < 12; i++) {
            twelve[i] = "c" + i + ".example";
        }
        String url2 = serve(200, discover(twelve), 200, Map.of());
        assertEquals(10, new HunterLeadSource("key", url2, icp).fetchLeads().size());
        assertEquals(10, searchHits.get());                          // credit cap: 10 per run
    }

    @Test
    void companiesAlreadyInTheCrmAreSkippedBeforeSpendingACredit() throws IOException {   // I-009
        String[] fifteen = new String[15];
        for (int i = 0; i < 15; i++) {
            fifteen[i] = "C" + i + ".example";
        }
        String url = serve(200, discover(fifteen), 200, Map.of());
        List<String> asked = new CopyOnWriteArrayList<>();
        List<LeadData> rows = new HunterLeadSource("key", url, icp, domain -> {
            asked.add(domain);
            return Integer.parseInt(domain.substring(1, domain.indexOf('.'))) < 12;   // c0..c11 are in the CRM
        }).fetchLeads();

        assertEquals("c0.example", asked.get(0));                    // domains are compared in lower case
        assertEquals(3, rows.size());                                // only c12, c13, c14 are new
        assertEquals(3, searchHits.get());                           // no credit spent on known companies
        assertEquals("domain=C12.example&limit=1&type=personal", searchQueries.get(0));
    }

    @Test
    void rateLimitIsHunters403PausesRetriesOnceThenNotifies() throws IOException {
        String url = serve(403, "{\"errors\":[{\"id\":\"too_many_requests\",\"code\":403}]}", 200, Map.of());
        IntegrationException e = assertThrows(IntegrationException.class,
                () -> new HunterLeadSource("key", url, icp).fetchLeads());
        assertTrue(e.getMessage().contains("rate limit"));
        assertTrue(e.getMessage().contains("HTTP 403"));
        assertEquals(2, discoverHits.get());
    }

    @Test
    void badKeyUsedUpCreditsAndOtherErrorsAreIntegrationErrors() throws IOException {
        String url = serve(401, "{\"errors\":[{\"id\":\"authentication_failed\",\"code\":401}]}", 200, Map.of());
        assertTrue(assertThrows(IntegrationException.class,
                () -> new HunterLeadSource("key", url, icp).fetchLeads()).getMessage().contains("hunter.apiKey"));
        server.stop(0);

        String url2 = serve(200, discover("a.example"), 429, Map.of());
        IntegrationException used = assertThrows(IntegrationException.class,
                () -> new HunterLeadSource("key", url2, icp).fetchLeads());
        assertTrue(used.getMessage().contains("HTTP 429"));
        assertTrue(used.getMessage().contains("credits"));
        server.stop(0);

        String url3 = serve(400, "{\"errors\":[{\"id\":\"wrong_params\",\"code\":400,\"details\":\"bad filter\"}]}",
                200, Map.of());
        assertTrue(assertThrows(IntegrationException.class,
                () -> new HunterLeadSource("key", url3, icp).fetchLeads()).getMessage().contains("bad filter"));
        server.stop(0);

        String url4 = serve(200, "<html>not json</html>", 200, Map.of());
        assertThrows(IntegrationException.class, () -> new HunterLeadSource("key", url4, icp).fetchLeads());
    }

    @Test
    void networkFailureAsksToCheckTheConnectionAndBlankKeyIsRejected() throws IOException {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        IntegrationException e = assertThrows(IntegrationException.class,
                () -> new HunterLeadSource("key", "http://127.0.0.1:" + closedPort + "/v2", icp).fetchLeads());
        assertTrue(e.getMessage().contains("internet connection"));
        assertThrows(IntegrationException.class, () -> new HunterLeadSource(" ", icp).fetchLeads());
    }
}
