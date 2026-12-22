/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 *  or more contributor license agreements. Licensed under the Elastic License
 *  2.0; you may not use this file except in compliance with the Elastic License
 *  2.0.
 */
package co.elastic.support.scrub;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScrubProcessorTest {

    private static final String NODES_INFO = "{\"cluster_name\":\"my-secret-cluster\","
            + "\"nodes\":{\"AbCdEfGhIjKlMnOpQrStUv\":{\"name\":\"secret-node-one\"},"
            + "\"ZyXwVuTsRqPoNmLkJiHgFe\":{\"name\":\"secret-node-two\"}}}";

    @Test
    void autoScrub_replacesClusterNodeIdsAndNodeNames() throws Exception {
        ScrubProcessor processor = new ScrubProcessor(NODES_INFO);

        String input = "cluster my-secret-cluster has nodes secret-node-one, secret-node-two "
                + "AbCdEfGhIjKlMnOpQrStUv ZyXwVuTsRqPoNmLkJiHgFe";
        String output = processor.processAutoscrub(input);

        assertFalse(output.contains("my-secret-cluster"), output);
        assertFalse(output.contains("secret-node-one"), output);
        assertFalse(output.contains("secret-node-two"), output);
        assertFalse(output.contains("AbCdEfGhIjKlMnOpQrStUv"), output);
        assertFalse(output.contains("ZyXwVuTsRqPoNmLkJiHgFe"), output);
        assertTrue(output.contains("has nodes"), "unrelated text must be preserved");
    }

    @Test
    void autoScrub_replacesNodeNamesWithRegexMetacharacters() throws Exception {
        String nodesWithMeta = "{\"cluster_name\":\"cluster+prod\","
                + "\"nodes\":{\"n1\":{\"name\":\"node (prod)\"},"
                + "\"n2\":{\"name\":\"node[1\"}}}";
        ScrubProcessor processor = new ScrubProcessor(nodesWithMeta);

        String input = "cluster cluster+prod has node (prod) and node[1";
        String output = processor.processAutoscrub(input);

        assertFalse(output.contains("cluster+prod"), output);
        assertFalse(output.contains("node (prod)"), output);
        assertFalse(output.contains("node[1"), output);
        assertTrue(output.contains("cluster ") && output.contains(" and "), output);
    }

    @Test
    void autoScrub_replacesIpv4LiteralsWithoutRegexOrPrefixCorruption() throws Exception {
        ScrubProcessor processor = new ScrubProcessor();

        String input = "hosts: 10.0.0.1, 10.0.0.12, ref 10a0b0c1";
        String output = processor.processAutoscrub(input);

        assertFalse(output.contains("10.0.0.1"), output);
        assertTrue(output.contains("ref 10a0b0c1"), "non-IP text must not be matched by dot wildcard: " + output);
        assertTrue(output.matches("hosts: \\d{3}\\.\\d{3}\\.\\d{3}\\.\\d{3}, \\d{3}\\.\\d{3}\\.\\d{3}\\.\\d{3}, ref 10a0b0c1"),
                "each IPv4 must be replaced as a complete address: " + output);
    }

    @Test
    @SuppressWarnings("unchecked")
    void processContentWithTokens_replacesMatchesContainingRegexMetacharacters() throws Exception {
        ScrubProcessor processor = new ScrubProcessor();
        Field tokensField = ScrubProcessor.class.getDeclaredField("tokens");
        tokensField.setAccessible(true);
        List<ScrubTokenEntry> tokens = (List<ScrubTokenEntry>) tokensField.get(null);
        List<ScrubTokenEntry> original = new ArrayList<>(tokens);
        try {
            tokens.clear();
            tokens.add(new ScrubTokenEntry("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}", List.of(), List.of()));

            String input = "contact ana+ops@corp.com for help";
            String output = processor.processContentWithTokens(input, "test.log");

            assertFalse(output.contains("ana+ops@corp.com"), output);
            assertTrue(output.startsWith("contact ") && output.endsWith(" for help"), output);
        } finally {
            tokens.clear();
            tokens.addAll(original);
        }
    }
}
