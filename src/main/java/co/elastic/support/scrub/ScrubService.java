/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 *  or more contributor license agreements. Licensed under the Elastic License
 *  2.0; you may not use this file except in compliance with the Elastic License
 *  2.0.
 */
package co.elastic.support.scrub;

import co.elastic.support.BaseService;
import co.elastic.support.Constants;
import co.elastic.support.diagnostics.DiagnosticException;
import co.elastic.support.util.FileTaskEntry;
import co.elastic.support.util.SystemProperties;
import co.elastic.support.util.SystemUtils;
import co.elastic.support.util.TaskEntry;
import co.elastic.support.util.ZipFileTaskEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public class ScrubService extends BaseService {

    private final Logger logger = LogManager.getLogger(ScrubService.class);

    public File exec(ScrubInputs inputs) throws DiagnosticException {
        ExecutorService executorService = null;
        String scrubDir = "";

        try {
            scrubDir = inputs.outputDir + SystemProperties.fileSeparator + "scrubbed-" + inputs.scrubbedFileBaseName;

            SystemUtils.refreshDir(scrubDir);

            // Redirect the log file output to the scrubbed output target location.
            createFileAppender(inputs.outputDir, "scrubber.log");
            executorService = Executors.newFixedThreadPool(inputs.workers);
            logger.info(Constants.CONSOLE, "Threadpool configured with {} workers.", inputs.workers);

            // Get a collection of entries to send parcel out to the task collection
            List<TaskEntry> entriesToScrub;
            String nodeString = "";
            switch (inputs.type) {
                case "zip":
                    entriesToScrub = collectZipEntries(inputs.scrub, scrubDir);
                    nodeString = getNodeInfoFromZip(inputs.scrub);
                    break;
                case "dir":
                    entriesToScrub = collectDirEntries(inputs.scrub, scrubDir);
                    nodeString = getNodeInfoFromDir(inputs.scrub);
                    break;
                default:
                    String rootDir = inputs.scrub.substring(0,
                            inputs.scrub.lastIndexOf(SystemProperties.fileSeparator));
                    entriesToScrub = collectDirEntries(inputs.scrub, rootDir);
            }

            ScrubProcessor processor;
            if (StringUtils.isNotEmpty(nodeString)) {
                processor = new ScrubProcessor(nodeString);
            } else {
                processor = new ScrubProcessor();
            }

            ArrayList<ScrubTask> tasks = new ArrayList<>();
            for (TaskEntry entry : entriesToScrub) {
                tasks.add(new ScrubTask(processor, entry, scrubDir));
            }

            List<Future<String>> futures = executorService.invokeAll(tasks);
            futures.forEach(e -> {
                try {
                    logger.debug("processed: " + e.get());
                } catch (Exception ex) {
                    logger.error(e);
                }
            });

            // Finish up by zipping it.
            return createArchive(scrubDir);
        } catch (Throwable throwable) {
            throw new DiagnosticException("Could not scrub archive", throwable);
        } finally {
            executorService.shutdown();
            closeLogs();
            SystemUtils.nukeDirectory(scrubDir);
        }
    }

    public List<TaskEntry> collectDirEntries(String filename, String scrubDir) {

        List<TaskEntry> entries = new ArrayList<>();
        File file = new File(filename);
        String path = file.getAbsolutePath();

        if (!file.isDirectory()) {
            entries.add(new FileTaskEntry(file, scrubDir));
        } else {
            FileUtils.listFiles(file, null, true)
                    .forEach(f -> {
                        TaskEntry te = new FileTaskEntry(f, path);
                        if (f.isDirectory()) {
                            new File(scrubDir + SystemProperties.fileSeparator + te.entryName()).mkdir();
                        } else {
                            entries.add(te);
                        }
                    });
        }

        return entries;
    }

    public List<TaskEntry> collectZipEntries(String filename, String scrubDir) {
        List<TaskEntry> archiveEntries = new ArrayList<>();
        try {
            ZipFile zf = new ZipFile.Builder().setFile(filename).get();
            Enumeration<ZipArchiveEntry> entries = zf.getEntries();
            if (!entries.hasMoreElements()) {
                return archiveEntries;
            }
            // Archives built by this tool contain only file entries, so the first
            // entry may be a file: derive the root prefix and keep that entry.
            String archiveName = zipRootPrefix(entries.nextElement().getName());
            entries = zf.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry zae = entries.nextElement();
                TaskEntry te = new ZipFileTaskEntry(zf, zae, archiveName);
                if (zae.isDirectory()) {
                    new File(scrubDir + SystemProperties.fileSeparator + te.entryName()).mkdir();
                } else {
                    archiveEntries.add(te);
                }
            }
        } catch (IOException e) {
            logger.error(Constants.CONSOLE, "Error obtaining zip file entries", e);
        }

        return archiveEntries;

    }

    private static String zipRootPrefix(String entryName) {
        int slash = entryName.indexOf('/');
        return slash >= 0 ? entryName.substring(0, slash + 1) : "";
    }

    private String getNodeInfoFromZip(String zipFile) {

        try (ZipFile zf = new ZipFile.Builder().setFile(zipFile).get()) {
            Enumeration<ZipArchiveEntry> entries = zf.getEntriesInPhysicalOrder();
            if (!entries.hasMoreElements()) {
                return "";
            }
            String rootPath = zipRootPrefix(entries.nextElement().getName());
            ZipArchiveEntry nodeEntry = zf.getEntry(rootPath + "nodes.json");
            if (nodeEntry == null) {
                return "";
            }
            return IOUtils.toString(zf.getInputStream(nodeEntry), "UTF-8");
        } catch (IOException e) {
            logger.error(Constants.CONSOLE, "Couldn't retrieve node artifacts for default scrub", e);
        }
        return "";
    }

    private String getNodeInfoFromDir(String dir) {

        try {
            File target = new File(dir + SystemProperties.fileSeparator + "nodes.json");
            if (target.exists()) {
                return FileUtils.readFileToString(target, "UTF-8");
            }
        } catch (IOException e) {
            logger.error(Constants.CONSOLE, "Couldn't retrieve node artifacts for default scrub");
            logger.error(e);
        }
        return "";
    }

}
