package com.bervan.photolibrary.queue;

import com.bervan.common.user.User;
import com.bervan.common.user.UserRepository;
import com.bervan.photolibrary.service.PhotoThumbnailService;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.amqp.rabbit.annotation.RabbitListener;

@Component
@Profile("!test && !it")
public class PhotoThumbnailQueueListener {
    private final PhotoThumbnailService thumbnailService;
    private final UserRepository userRepository;

    public PhotoThumbnailQueueListener(PhotoThumbnailService thumbnailService, UserRepository userRepository) {
        this.thumbnailService = thumbnailService;
        this.userRepository = userRepository;
    }

    @RabbitListener(queues = PhotoThumbnailQueueConfig.QUEUE_NAME, concurrency = "1")
    public void process(PhotoThumbnailJob job) {
        try {
            User user = userRepository.findByUsername(job.username())
                    .orElseThrow(() -> new IllegalStateException("Thumbnail owner no longer exists"));
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
            SecurityContextHolder.setContext(context);
            thumbnailService.processQueuedThumbnail(job);
        } catch (Exception e) {
            thumbnailService.failQueuedThumbnail(job.photoId(), e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
