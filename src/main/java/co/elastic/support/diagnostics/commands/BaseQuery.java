/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 *  or more contributor license agreements. Licensed under the Elastic License
 *  2.0; you may not use this file except in compliance with the Elastic License
 *  2.0.
 */
package co.elastic.support.diagnostics.commands;

import co.elastic.support.Constants;
import co.elastic.support.diagnostics.chain.Command;
import co.elastic.support.rest.RestClient;
import co.elastic.support.rest.RestEntry;
import co.elastic.support.rest.RestResult;
import co.elastic.support.util.JsonYamlUtils;
import co.elastic.support.util.SystemProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

public abstract class BaseQuery implements Command {

    private final Logger logger = LogManager.getLogger(BaseQuery.class);

    /** Number of documents requested per page for entries flagged with `paginate`. */
    static final int PAGE_SIZE = 500;

    /*
     * This class has shared functionality for both the Elasticsearch and
     * Logstash based REST calls. It interates through set of endpoints from the
     * configuration and executes each. In all cases the results are written
     * directly to disk to a successful access. For some specialized configured
     * cases such as the node and shard calls, a failure will result in a reattempt
     * after the configured number of seconds.
     */
    public int runQueries(RestClient restClient, List<RestEntry> entries, String tempDir, int retries, int pause) {

        // Run through the query list, first pass. If anything that's retryable failed the
        // RestEntry will be in the returned retry list.
        List<RestEntry> retryList = execQueryList(restClient, entries, tempDir);
        int totalRetries = retryList.size();

        for (int i = 0; i < retries; i++) {
            // If no failed entries are in the list, get out
            if (retryList.size() == 0) {
                break;
            }

            // Wait the configured pause time before trying again
            try {
                logger.warn(Constants.CONSOLE, "Some calls failed but were flagged as recoverable: retrying in {} seconds.", pause / 1000);
                Thread.sleep(pause);
            } catch (Exception e) {
                logger.info(Constants.CONSOLE,  "Failed pause on error.", e);
            }

            retryList = execQueryList(restClient, retryList, tempDir);
            totalRetries += retryList.size();

        }
        return totalRetries;
    }

    List<RestEntry> execQueryList(RestClient restClient, List<RestEntry> calls, String tempdir){

        List<RestEntry> retryFailed = new ArrayList<>();

        for (RestEntry entry : calls) {
            try {
                String subdir = entry.getSubdir();
                if(StringUtils.isEmpty(subdir)){
                    subdir = tempdir;
                }
                else {
                    subdir = tempdir + SystemProperties.fileSeparator + subdir;
                    File nestedFolder = new File(subdir);
                    if( ! nestedFolder.isDirectory() ){
                        nestedFolder.mkdir();
                    }
                }
                String fileName = subdir + SystemProperties.fileSeparator + entry.getName() + entry.getExtension();
                restClient.setCurrentRestEntry(entry);
                logger.debug("Execute RestClient: {} with extra headers: {}", entry.getName(), entry.getExtraHeaders());
                RestResult restResult = restClient.execQuery(entry.getUrl(), fileName);
                if (restResult.isValid()) {
                    logger.info(Constants.CONSOLE, "Results written to: {}", fileName);
                }
                else{
                    if(entry.isRetry() && restResult.isRetryable()){
                        retryFailed.add(entry);
                        logger.info("{}   {}  failed.", entry.getName(), entry.getUrl());
                        logger.info(restResult.formatStatusMessage("Flagged for retry."));
                    }
                    else{
                        logger.info(Constants.CONSOLE, "{}   {}  failed. Bypassing", entry.getName(), entry.getUrl());
                        logger.info(Constants.CONSOLE, restResult.formatStatusMessage("See archived diagnostics.log for more detail."));
                    }
                }
            } catch (Exception e) {
                // Something happens just log it and go to the next query.
                logger.error( "Error occurred executing query {}", entry.getName() + " - " + entry.getUrl(), e);
                continue;
            }

        }
        return retryFailed;

    }

    String getFromSizeUrl(RestEntry action, int from, int size, String sizeField) {
        String url = action.getUrl();
        String prefix = URI.create(url).getQuery() != null ? "&" : "?";
        return url + prefix + "from=" + from + "&" + sizeField + "=" + size;
    }

    /**
     * Adds the entry (or its pages) to the query list. Entries not flagged with `paginate` are added unchanged.
     * Flagged entries are paged with from/size: the API is run once with size=1 to read the total
     * ("count", or "total" as a fallback). If everything fits in one page the original entry is kept;
     * otherwise the first page keeps the original file name and later pages are suffixed _2, _3, ...
     */
    void addPagedEntries(RestClient client, List<RestEntry> queries, RestEntry action) {
        if (!action.isPageable()) {
            queries.add(action);
            return;
        }

        int total = 0;
        try {
            client.setCurrentRestEntry(action);
            RestResult res = client.execQuery(getFromSizeUrl(action, 0, 1, action.getPageableFieldName()));
            if (res.isValid()) {
                JsonNode root = JsonYamlUtils.createJsonNodeFromString(res.toString());
                total = root.path("count").asInt(root.path("total").asInt(0));
            }
        } catch (Exception e) {
            logger.warn("Unable to determine page count for {}, running without pagination.", action.getName(), e);
        } finally {
            client.setCurrentRestEntry(null);
        }

        if (total <= PAGE_SIZE) {
            queries.add(action);
            return;
        }

        int pages = (int) Math.ceil((double) total / PAGE_SIZE);
        for (int page = 1; page <= pages; page++) {
            String name = page == 1 ? action.getName() : String.format("%s_%d", action.getName(), page);
            RestEntry paged = new RestEntry(
                name, action.getSubdir(), action.getExtension(), action.isRetry(),
                getFromSizeUrl(action, (page - 1) * PAGE_SIZE, PAGE_SIZE, action.getPageableFieldName()),
                action.isShowErrors()
            );
            paged.setExtraHeaders(action.getExtraHeaders());
            queries.add(paged);
        }
    }
}
