/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 *  or more contributor license agreements. Licensed under the Elastic License
 *  2.0; you may not use this file except in compliance with the Elastic License
 *  2.0.
 */
package co.elastic.support.scrub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScrubServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void exec_zipWithFileOnlyEntries_scrubsAllEntries() throws Exception {
        // Zips produced by the diagnostic tool contain file entries only (no directory entries).
        File inputZip = tempDir.resolve("local-diagnostics-20250331.zip").toFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(inputZip))) {
            addEntry(zos, "root/a.log", "connect from 10.20.30.40");
            addEntry(zos, "root/nodes.json", "{\"nodes\":{}}");
            addEntry(zos, "root/sub/b.log", "connect from 10.20.30.41");
        }

        ScrubInputs inputs = new ScrubInputs();
        inputs.scrub = inputZip.getAbsolutePath();
        inputs.outputDir = tempDir.resolve("out").toString();
        inputs.type = "zip";
        inputs.scrubbedFileBaseName = "local-diagnostics-20250331";
        inputs.workers = 1;

        File outputZip = new ScrubService().exec(inputs);
        assertNotNull(outputZip);
        assertTrue(outputZip.exists());

        Set<String> names = new HashSet<>();
        try (ZipFile zf = new ZipFile(outputZip)) {
            zf.stream().filter(e -> !e.isDirectory()).forEach(e -> names.add(e.getName()));
        }
        assertEquals(3, names.size(), names.toString());
        assertTrue(names.stream().anyMatch(n -> n.endsWith("a.log")), names.toString());
        assertTrue(names.stream().anyMatch(n -> n.endsWith("nodes.json")), names.toString());
        assertTrue(names.stream().anyMatch(n -> n.endsWith("b.log")), names.toString());
    }

    private static void addEntry(ZipOutputStream zos, String name, String content) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
