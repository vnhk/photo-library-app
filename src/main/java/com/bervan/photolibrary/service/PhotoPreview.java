package com.bervan.photolibrary.service;

import com.bervan.logging.JsonLogger;
import com.bervan.photolibrary.model.MediaType;
import jakarta.annotation.PostConstruct;
import net.coobird.thumbnailator.Thumbnails;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Produce JPEG bytes in memory. All source files are read-only. */
@Component
public class PhotoPreview {
    private static final int MAX_BYTES = 12 * 1024 * 1024;
    // Restrict input to individual media files. A renamed playlist must never open other files.
    private static final String MEDIA_FORMATS = "mov,matroska,asf,avi,mpeg,mpegts,ogg,heif,"
            + "jpeg_pipe,png_pipe,bmp_pipe,webp_pipe,tiff_pipe,gif";
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "photo-library");
    private final Semaphore slots = new Semaphore(2);
    private final String ffmpeg;
    private final String dcraw;

    public PhotoPreview() {
        this("ffmpeg", "dcraw");
    }

    PhotoPreview(String ffmpeg, String dcraw) {
        this.ffmpeg = ffmpeg;
        this.dcraw = dcraw;
    }

    @PostConstruct
    void reportSupport() {
        String decoders = probe(ffmpeg, "-hide_banner", "-decoders");
        log.info("Photo preview decoder probe ffmpeg={} AV1={} HEVC={} TIFF={} cameraRawTool={}",
                !decoders.isBlank(), decoders.contains(" av1 "), decoders.contains(" hevc "),
                decoders.contains(" tiff "), probe(dcraw).toLowerCase(java.util.Locale.ROOT).contains("dcraw"));
    }

    private String probe(String... command) {
        try {
            return new String(run(List.of(new ProcessBuilder(command).redirectErrorStream(true)), 5, true),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    byte[] jpeg(File file, int size) {
        if (file == null || !file.isFile() || PhotoFormats.type(file.getName()) == null) return null;
        try {
            if (!slots.tryAcquire(3, TimeUnit.SECONDS)) return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        try {
            boolean raw = PhotoFormats.cameraRaw(file.getName());
            if (!raw && PhotoFormats.type(file.getName()) == MediaType.PHOTO) {
                try {
                    var bytes = new ByteArrayOutputStream();
                    Thumbnails.of(file).size(size, size).outputFormat("jpg").outputQuality(0.86).toOutputStream(bytes);
                    return bytes.toByteArray();
                } catch (IOException | RuntimeException e) {
                    log.debug("ImageIO preview unavailable for extension={}", PhotoFormats.extension(file.getName()));
                }
            }
            if (raw) {
                byte[] converted = convert(file, size, true);
                if (converted != null) return converted;
            }
            return convert(file, size, false);
        } finally {
            slots.release();
        }
    }

    private byte[] convert(File file, int size, boolean raw) {
        String path = file.getAbsolutePath();
        var scale = "scale='min(" + size + ",iw)':'min(" + size + ",ih)':force_original_aspect_ratio=decrease";
        var encoder = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-protocol_whitelist",
                raw ? "pipe" : "file", "-format_whitelist", raw ? "ppm_pipe,image2pipe" : MEDIA_FORMATS,
                "-threads", "2", "-i", raw ? "pipe:0" : path,
                "-frames:v", "1", "-vf", scale, "-f", "image2pipe", "-vcodec", "mjpeg", "-q:v", "3", "pipe:1");
        try {
            // dcraw writes half-size RGB to stdout. Never create an adjacent file in the user's library.
            var pipeline = raw ? List.of(new ProcessBuilder(dcraw, "-c", "-h", "-w", path), encoder) : List.of(encoder);
            byte[] result = run(pipeline, 25, false);
            return result.length > 2 && result[0] == (byte) 0xff && result[1] == (byte) 0xd8 ? result : null;
        } catch (IOException e) {
            log.debug("Preview conversion failed extension={} raw={} reason={}",
                    PhotoFormats.extension(file.getName()), raw, e.getMessage());
            return null;
        }
    }

    private static byte[] run(List<ProcessBuilder> commands, int seconds, boolean probe) throws IOException {
        commands.forEach(command -> command.redirectError(ProcessBuilder.Redirect.DISCARD));
        List<Process> processes = ProcessBuilder.startPipeline(commands);
        Runnable stop = () -> processes.stream().filter(Process::isAlive).forEach(Process::destroyForcibly);
        CompletableFuture.delayedExecutor(seconds, TimeUnit.SECONDS).execute(stop);
        try (var input = processes.get(processes.size() - 1).getInputStream()) {
            processes.get(0).getOutputStream().close();
            byte[] data = input.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) throw new IOException("Preview size limit exceeded");
            for (var process : processes) {
                if (process.waitFor() != 0 && !probe) throw new IOException("Decoder unavailable or unsupported file");
            }
            return data;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        } finally {
            stop.run();
        }
    }
}
