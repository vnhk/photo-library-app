package com.bervan.photolibrary.queue;

import java.util.UUID;

public record PhotoThumbnailJob(UUID photoId, String username, String sourceFilePath, byte[] thumbnailBytes) {
}
