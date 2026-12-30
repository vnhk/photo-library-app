package com.bervan.photolibrary.service;

import com.bervan.filestorage.model.Metadata;
import com.bervan.logging.JsonLogger;
import com.bervan.photolibrary.model.MediaType;
import com.bervan.photolibrary.model.PhotoItem;

import java.util.Map;
import java.util.TreeMap;

final class PhotoLoadReport {
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "photo-library");
    private final Map<String, Integer> formats = new TreeMap<>();
    private final Map<String, Integer> reasons = new TreeMap<>();
    private int photos, videos, skipped, errors;

    void indexed(PhotoItem entry) {
        formats.merge(entry.getExtension(), 1, Integer::sum);
        if (entry.getMediaType() == MediaType.PHOTO) photos++;
        else videos++;
    }

    void error(Metadata row, String reason) {
        report(row, reason, true);
    }

    void skip(Metadata row, String reason) {
        report(row, reason, false);
    }

    private void report(Metadata row, String reason, boolean error) {
        String ext = PhotoFormats.extension(row.getFilename());
        if (!ext.matches("[a-z0-9]{1,14}")) ext = "unknown";
        if (error) errors++;
        else skipped++;
        reasons.merge(reason + "/" + ext, 1, Integer::sum);
        String message = "Photo index skip id={} extension={} reason={}";
        if (error) log.error(message, row.getId(), ext, reason);
        else if ("unsupported-format".equals(reason)) log.warn(message, row.getId(), ext, reason);
        else log.debug(message, row.getId(), ext, reason);
    }

    String summary() {
        return "Photo index examined=" + (photos + videos + skipped + errors) + " photos=" + photos
                + " videos=" + videos + " skipped=" + skipped + " errors=" + errors
                + " indexedByFormat=" + formats + " excludedByReasonAndFormat=" + reasons;
    }
}
