/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 *  or more contributor license agreements. Licensed under the Elastic License
 *  2.0; you may not use this file except in compliance with the Elastic License
 *  2.0.
 */
package co.elastic.support.diagnostics.commands;

import co.elastic.support.rest.RestClient;
import co.elastic.support.rest.RestEntry;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static co.elastic.support.testutil.ContainerTestHelper.loadDiagConfig;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Covers the from/size paging in {@link BaseQuery#addPagedEntries}, used by {@link RunClusterQueries}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PagedQueriesTest {

    private final BaseQuery[] runners = {new RunClusterQueries()};

    private WireMockServer wireMockServer;

    @BeforeAll
    void startMockServer() {
        wireMockServer = new WireMockServer(wireMockConfig().bindAddress("127.0.0.1").dynamicPort());
        wireMockServer.start();
    }

    @AfterAll
    void stopMockServer() {
        wireMockServer.stop();
    }

    @BeforeEach
    void resetStubs() {
        wireMockServer.resetAll();
    }

    private RestClient clientForMock() {
        var config = loadDiagConfig();
        return RestClient.getClient(
                "127.0.0.1", wireMockServer.port(), "http",
                "", "", "", 8080, "", "", "", "",
                false, config.extraHeaders,
                config.connectionTimeout, config.connectionRequestTimeout, config.socketTimeout);
    }

    private static RestEntry pageable(String url) {
        return new RestEntry("transform", "commercial", ".json", false, url, true, "size", false);
    }

    @Test
    void nonPageableEntry_addedUnchanged_noRequestMade() {
        RestEntry entry = new RestEntry("nodes", "", ".json", false, "/_nodes", true);
        for (BaseQuery runner : runners) {
            List<RestEntry> out = new ArrayList<>();
            try (RestClient client = clientForMock()) {
                runner.addPagedEntries(client, out, entry);
            }
            assertEquals(1, out.size());
            assertSame(entry, out.get(0));
        }
        assertEquals(0, wireMockServer.getAllServeEvents().size());
    }

    @Test
    void smallResult_keepsOriginalEntry() {
        wireMockServer.stubFor(any(anyUrl()).willReturn(aResponse().withBody("{\"count\":42}")));
        RestEntry entry = pageable("/_transform");
        for (BaseQuery runner : runners) {
            List<RestEntry> out = new ArrayList<>();
            try (RestClient client = clientForMock()) {
                runner.addPagedEntries(client, out, entry);
            }
            assertEquals(1, out.size());
            assertSame(entry, out.get(0));
        }
    }

    @Test
    void probeRequestUsesFromZeroSizeOne() {
        wireMockServer.stubFor(any(anyUrl()).willReturn(aResponse().withBody("{\"count\":1}")));
        try (RestClient client = clientForMock()) {
            runners[0].addPagedEntries(client, new ArrayList<>(), pageable("/_transform"));
        }
        assertEquals(1, wireMockServer.countRequestsMatching(
                com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor(urlEqualTo("/_transform?from=0&size=1")).build()).getCount());
    }

    @Test
    void largeResult_splitIntoPages_firstKeepsName() {
        // 1201 items at 500/page => 3 pages
        wireMockServer.stubFor(any(urlPathEqualTo("/_transform")).willReturn(aResponse().withBody("{\"count\":1201}")));
        for (BaseQuery runner : runners) {
            List<RestEntry> out = new ArrayList<>();
            try (RestClient client = clientForMock()) {
                runner.addPagedEntries(client, out, pageable("/_transform"));
            }
            assertEquals(3, out.size());
            assertEquals("transform", out.get(0).getName());
            assertEquals("transform_2", out.get(1).getName());
            assertEquals("transform_3", out.get(2).getName());
            assertEquals("/_transform?from=0&size=500", out.get(0).getUrl());
            assertEquals("/_transform?from=500&size=500", out.get(1).getUrl());
            assertEquals("/_transform?from=1000&size=500", out.get(2).getUrl());
            assertEquals("commercial", out.get(2).getSubdir());
        }
    }

    @Test
    void exactlyOnePageBoundary_notSplit() {
        wireMockServer.stubFor(any(anyUrl()).willReturn(aResponse().withBody("{\"count\":500}")));
        List<RestEntry> out = new ArrayList<>();
        try (RestClient client = clientForMock()) {
            runners[0].addPagedEntries(client, out, pageable("/_transform"));
        }
        assertEquals(1, out.size());
    }

    @Test
    void existingQueryString_usesAmpersand() {
        wireMockServer.stubFor(any(urlPathEqualTo("/_transform/_stats")).willReturn(aResponse().withBody("{\"count\":600}")));
        List<RestEntry> out = new ArrayList<>();
        try (RestClient client = clientForMock()) {
            runners[0].addPagedEntries(client, out, pageable("/_transform/_stats?basic=true"));
        }
        assertEquals(2, out.size());
        assertEquals("/_transform/_stats?basic=true&from=0&size=500", out.get(0).getUrl());
        assertEquals("/_transform/_stats?basic=true&from=500&size=500", out.get(1).getUrl());
    }

    @Test
    void totalFieldUsedWhenCountMissing() {
        wireMockServer.stubFor(any(anyUrl()).willReturn(aResponse().withBody("{\"total\":900}")));
        List<RestEntry> out = new ArrayList<>();
        try (RestClient client = clientForMock()) {
            runners[0].addPagedEntries(client, out, pageable("/_transform"));
        }
        assertEquals(2, out.size());
    }

    @Test
    void probeFailure_fallsBackToOriginalEntry() {
        wireMockServer.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(500).withBody("boom")));
        RestEntry entry = pageable("/_transform");
        List<RestEntry> out = new ArrayList<>();
        try (RestClient client = clientForMock()) {
            runners[0].addPagedEntries(client, out, entry);
        }
        assertEquals(1, out.size());
        assertSame(entry, out.get(0));
    }

    @Test
    void extraHeadersCopiedToPages() {
        wireMockServer.stubFor(any(urlPathEqualTo("/_transform")).willReturn(aResponse().withBody("{\"count\":1000}")));
        RestEntry entry = new RestEntry("transform", "commercial", ".json", false, "/_transform", true, "size", false,
            Map.of("X-Test", "yes"));
        List<RestEntry> out = new ArrayList<>();
        try (RestClient client = clientForMock()) {
            runners[0].addPagedEntries(client, out, entry);
        }
        assertEquals(2, out.size());
        out.forEach(e -> assertEquals(Map.of("X-Test", "yes"), e.getExtraHeaders()));
    }
}
