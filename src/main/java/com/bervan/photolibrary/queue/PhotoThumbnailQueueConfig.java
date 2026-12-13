package com.bervan.photolibrary.queue;

import org.springframework.amqp.core.Queue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.util.Map;

@Configuration
@Profile("!test && !it")
public class PhotoThumbnailQueueConfig {
    public static final String QUEUE_NAME = "PHOTO_THUMBNAILS_QUEUE";

    @Bean
    public Queue photoThumbnailQueue() {
        return new Queue(QUEUE_NAME, true, false, false,
                Map.of("x-max-length", 500, "x-overflow", "reject-publish"));
    }
}
