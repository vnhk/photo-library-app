package com.bervan.photolibrary.model;

import java.util.UUID;

public record PhotoThumbnailResult(UUID id, Status status, byte[] thumbnailBytes, Integer retryAfterSeconds) {
    public enum Status {
        READY,
        PENDING,
        REJECTED,
        NOT_FOUND
    }

    public static PhotoThumbnailResult ready(UUID id, byte[] bytes) {
        return new PhotoThumbnailResult(id, Status.READY, bytes, null);
    }

    public static PhotoThumbnailResult pending(UUID id, int retryAfterSeconds) {
        return new PhotoThumbnailResult(id, Status.PENDING, null, retryAfterSeconds);
    }

    public static PhotoThumbnailResult rejected(UUID id, int retryAfterSeconds) {
        return new PhotoThumbnailResult(id, Status.REJECTED, null, retryAfterSeconds);
    }

    public static PhotoThumbnailResult notFound(UUID id) {
        return new PhotoThumbnailResult(id, Status.NOT_FOUND, null, null);
    }
}
