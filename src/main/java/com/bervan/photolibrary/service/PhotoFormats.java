package com.bervan.photolibrary.service;

import com.bervan.photolibrary.model.MediaType;

import java.util.*;

import static java.util.Map.entry;

public final class PhotoFormats {
    private PhotoFormats() {}

    private static final Map<String, String> TYPES = Map.ofEntries(
            entry("jpg", "image/jpeg"), entry("jpeg", "image/jpeg"), entry("jpe", "image/jpeg"),
            entry("png", "image/png"), entry("webp", "image/webp"), entry("gif", "image/gif"),
            entry("bmp", "image/bmp"), entry("heic", "image/heic"), entry("heif", "image/heif"),
            entry("hif", "image/heif"), entry("avif", "image/avif"),
            entry("tiff", "image/tiff"), entry("tif", "image/tiff"),
            entry("dng", "image/x-adobe-dng"), entry("raw", "image/x-raw"),
            entry("cr2", "image/x-canon-cr2"), entry("nef", "image/x-nikon-nef"),
            entry("mp4", "video/mp4"), entry("m4v", "video/x-m4v"), entry("mov", "video/quicktime"),
            entry("webm", "video/webm"), entry("mkv", "video/x-matroska"), entry("avi", "video/x-msvideo"),
            entry("mpg", "video/mpeg"), entry("mpeg", "video/mpeg"), entry("3gp", "video/3gpp"),
            entry("mts", "video/mp2t"), entry("m2ts", "video/mp2t"), entry("ogv", "video/ogg"),
            entry("wmv", "video/x-ms-wmv"));

    public static List<String> extensions() {
        return TYPES.keySet().stream().sorted().toList();
    }

    static String extension(String filename) {
        if (filename == null || filename.lastIndexOf('.') < 1) return "";
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    public static String mime(String filename) {
        return TYPES.getOrDefault(extension(filename), "application/octet-stream");
    }

    static MediaType type(String filename) {
        String mime = mime(filename);
        if (mime.startsWith("image/")) return MediaType.PHOTO;
        if (mime.startsWith("video/")) return MediaType.VIDEO;
        return null;
    }

    static boolean cameraRaw(String filename) {
        return mime(filename).startsWith("image/x-");
    }

    static String exclusion(String path, String name) {
        if (name == null || name.isBlank()) return "missing-filename";
        if ("library-data.json".equalsIgnoreCase(name)) return "library-data";
        if (name.startsWith("._")) return "appledouble";
        if (path != null && Arrays.stream(path.replace('\\', '/').split("/"))
                .anyMatch(".thumbnails"::equalsIgnoreCase)) return "thumbnail";
        return type(name) == null ? "unsupported-format" : null;
    }
}
