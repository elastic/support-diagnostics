/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 *  or more contributor license agreements. Licensed under the Elastic License
 *  2.0; you may not use this file except in compliance with the Elastic License
 *  2.0.
 */
package co.elastic.support.rest;

import co.elastic.support.Constants;
import co.elastic.support.diagnostics.DiagnosticException;
import co.elastic.support.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestEntryConfigTest {
    private Map<String, Object> load(String resource) throws DiagnosticException {
        return JsonYamlUtils.readYamlFromClasspath(resource, true);
    }

    @Test
    void buildEntryMap_elasticsearch_containsCommonKeys() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.ES_REST);
        Map<String, RestEntry> entries = new RestEntryConfig("9.3.0").buildEntryMap(raw);

        assertTrue(entries.containsKey("cat_health"), "Expected cat_health in ES entry map");
        assertTrue(entries.containsKey("cat_indices"), "Expected cat_indices in ES entry map");
        assertTrue(entries.containsKey("cat_nodes"), "Expected cat_nodes in ES entry map");
    }

    @Test
    void buildEntryMap_kibana_containsCommonKeys() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.KIBANA_REST);
        Map<String, RestEntry> entries = new RestEntryConfig("9.3.0").buildEntryMap(raw);

        assertFalse(entries.isEmpty(), "Expected non-empty Kibana entry map");
        assertTrue(entries.containsKey("kibana_alerts_health"), "Expected kibana_alerts_health in map");
    }

    @Test
    void buildEntryMap_logstash_containsCommonKeys() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.LS_REST);
        Map<String, RestEntry> entries = new RestEntryConfig("9.3.0").buildEntryMap(raw);

        assertTrue(entries.containsKey("logstash_node"), "Expected logstash_node in entry map");
        assertTrue(entries.containsKey("logstash_node_stats"), "Expected logstash_node_stats in entry map");
    }

    @Test
    void buildEntryMap_versionFilter_excludesOldOnlyEntries() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.ES_REST);
        // cat_aliases has ">= 0.9.0 < 5.1.1" and ">= 5.1.1 < 7.7.0" and ">= 7.7.0" entries
        // building for 9.3.0 should include the ">= 7.7.0" variant, not the older ones
        Map<String, RestEntry> entries = new RestEntryConfig("9.3.0").buildEntryMap(raw);

        assertTrue(entries.containsKey("cat_aliases"), "cat_aliases should be present for 9.3.0");
        // The URL for >= 7.7.0 includes expand_wildcards
        assertTrue(entries.get("cat_aliases").getUrl().contains("expand_wildcards"),
                "Expected >=7.7.0 URL variant for cat_aliases");
    }

    @Test
    void buildEntryMap_catIndices_includesCreationDateFrom713() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.ES_REST);

        String before = urlFor(raw, "7.12.0");
        assertTrue(before.contains("expand_wildcards=all"), "7.12 should still expand wildcards");
        assertFalse(before.contains("creation.date"), "creation.date is only valid from 7.13");

        String atBoundary = urlFor(raw, "7.13.0");
        assertTrue(atBoundary.contains("creation.date,creation.date.string"),
                "7.13 should request creation date columns");
        assertTrue(atBoundary.contains("expand_wildcards=all"), "7.13 should still expand wildcards");

        String current = urlFor(raw, "9.3.0");
        assertTrue(current.contains("creation.date,creation.date.string"),
                "Current versions should request creation date columns");
    }

    @Test
    void buildEntryMap_documentCount_onlyCollectedOnce() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.ES_REST);

        Map<String, RestEntry> legacy = new RestEntryConfig("1.7.6").buildEntryMap(raw);
        assertTrue(legacy.containsKey("cat_count"), "cat_count should be collected before 2.0.0");
        assertFalse(legacy.containsKey("count"), "count is only available from 2.0.0");

        Map<String, RestEntry> current = new RestEntryConfig("9.3.0").buildEntryMap(raw);
        assertTrue(current.containsKey("count"), "count should be collected from 2.0.0");
        assertFalse(current.containsKey("cat_count"), "cat_count duplicates count from 2.0.0");
    }

    private static String urlFor(Map<String, Object> raw, String version) {
        return new RestEntryConfig(version).buildEntryMap(raw).get("cat_indices").getUrl();
    }

    @Test
    void buildEntryMap_modeFilter_excludesFullOnlyInLightMode() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.ES_REST);
        Map<String, RestEntry> fullEntries = new RestEntryConfig("9.3.0", "full").buildEntryMap(raw);
        Map<String, RestEntry> lightEntries = new RestEntryConfig("9.3.0", "light").buildEntryMap(raw);

        assertTrue(fullEntries.size() >= lightEntries.size(),
                "Full mode should have >= entries compared to light mode");
    }

    @Test
    void buildEntryMap_extraHeaders_areParsedAndStringified() {
        Map<String, Object> config = Map.of(
            "with_headers", Map.of("versions", Map.of(">= 8.0.0", Map.of("url", "/a", "extra-headers", Map.of("elastic-api-version", 1)))),
            "no_headers", Map.of("versions", Map.of(">= 8.0.0", Map.of("url", "/b"))),
            "plain", Map.of("versions", Map.of(">= 8.0.0", "/c"))
        );
        Map<String, RestEntry> entries = new RestEntryConfig("9.3.0").buildEntryMap(config);

        assertEquals(Map.of("elastic-api-version", "1"), entries.get("with_headers").getExtraHeaders());
        assertTrue(entries.get("no_headers").getExtraHeaders().isEmpty());
        assertTrue(entries.get("plain").getExtraHeaders().isEmpty());
    }

    @Test
    void buildEntryMap_kibana_prebuiltStatusHasVersionSpecificHeaders() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.KIBANA_REST);

        Map<String, RestEntry> v8 = new RestEntryConfig("8.15.0").buildEntryMap(raw);
        assertEquals(
            Map.of("elastic-api-version", "1", "x-elastic-internal-origin", "kibana"),
            v8.get("kibana_detection_engine_rules_prebuilt_status").getExtraHeaders()
        );

        Map<String, RestEntry> v9 = new RestEntryConfig("9.3.0").buildEntryMap(raw);
        assertEquals(
            Map.of("x-elastic-internal-origin", "kibana"),
            v9.get("kibana_detection_engine_rules_prebuilt_status").getExtraHeaders()
        );
    }

    @Test
    void buildEntryMap_kibana_prepackagedStatusHasApiVersionHeader() throws DiagnosticException {
        Map<String, Object> raw = load(Constants.KIBANA_REST);
        Map<String, RestEntry> entries = new RestEntryConfig("9.3.0").buildEntryMap(raw);

        assertEquals(
            Map.of("elastic-api-version", "2023-10-31"),
            entries.get("kibana_detection_engine_rules_prepackaged_status").getExtraHeaders()
        );
    }

    @Test
    void copyWithNewUrl_preservesExtraHeaders() {
        RestEntry entry = new RestEntry("n", "", ".json", false, "/a", true, null, true, Map.of("h", "v"));

        assertEquals(Map.of("h", "v"), entry.copyWithNewUrl("/s/x/a", "space_x").getExtraHeaders());
    }
}
