package com.bervan.photolibrary.service;

import com.bervan.filestorage.model.BervanMockMultiPartFile;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.model.UploadResponse;
import com.bervan.filestorage.service.FileDBStorageService;
import com.bervan.filestorage.service.FileDiskStorageService;
import com.bervan.filestorage.service.FileServiceManager;
import com.bervan.filestorage.service.FileStorageOwnerService;
import com.bervan.filestorage.service.StartupMetadataLoader;
import com.bervan.common.user.User;
import com.bervan.logging.JsonLogger;
import com.bervan.photolibrary.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class PhotoStorageService {
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "photo-library");

    private final FileServiceManager fileServiceManager;
    private final FileDiskStorageService fileDiskStorageService;
    private final FileDBStorageService fileDBStorageService;
    private final PhotoThumbnailService thumbnailService;
    private final PhotoMetadataExtractorService extractorService;
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Value("${photo-library.file-storage-relative-path:/Photo Library}")
    private String photoRelativePath;

    private final Map<UUID, OwnerCache> cachesByOwner = new ConcurrentHashMap<>();
    private final ThreadLocal<User> startupOwner = new ThreadLocal<>();
    private final FileStorageOwnerService ownerService;
    private final StartupMetadataLoader startupMetadataLoader;

    public PhotoStorageService(FileServiceManager fileServiceManager,
                               FileDiskStorageService fileDiskStorageService,
                               FileDBStorageService fileDBStorageService,
                               PhotoThumbnailService thumbnailService,
                               PhotoMetadataExtractorService extractorService,
                               FileStorageOwnerService ownerService,
                               StartupMetadataLoader startupMetadataLoader) {
        this.fileServiceManager = fileServiceManager;
        this.fileDiskStorageService = fileDiskStorageService;
        this.fileDBStorageService = fileDBStorageService;
        this.thumbnailService = thumbnailService;
        this.extractorService = extractorService;
        this.ownerService = ownerService;
        this.startupMetadataLoader = startupMetadataLoader;
    }

    @PostConstruct
    public void init() {
        try {
            reloadLibrary();
        } catch (Exception e) {
            log.error("Failed to initialize photo library", e);
        }
    }

    public String getPhotoRelativePath() {
        String path = (photoRelativePath != null && !photoRelativePath.isBlank() && !photoRelativePath.startsWith("${"))
                ? photoRelativePath.trim()
                : "/Photo Library";
        if (!path.startsWith("/")) path = "/" + path;
        while (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    public Path getPhotoLibraryRoot() {
        return fileDiskStorageService.getFile(getPhotoRelativePath(), cache().owner.getUsername());
    }

    private OwnerCache cache() {
        User owner = startupOwner.get();
        if (owner == null) owner = ownerService.currentUser();
        User resolvedOwner = owner;
        return cachesByOwner.computeIfAbsent(resolvedOwner.getId(), ignored -> new OwnerCache(resolvedOwner));
    }

    private String ensureStoragePathEndsWithSlash(String path) {
        if (path == null || path.isBlank()) return "/";
        return path.endsWith("/") ? path : path + "/";
    }

    public synchronized void reloadLibrary() {
        log.info("Loading Photo Library metadata from database: {}", getPhotoRelativePath());
        PhotoLoadReport report = new PhotoLoadReport();
        Map<User, List<Metadata>> grouped = startupMetadataLoader.load(getPhotoRelativePath(), report::error);
        cachesByOwner.clear();
        for (Map.Entry<User, List<Metadata>> ownerEntry : grouped.entrySet()) {
            User owner = ownerEntry.getKey();
            startupOwner.set(owner);
            try {
                OwnerCache ownerCache = cache();
                loadLibraryData(owner.getUsername());
                for (Metadata metadata : ownerEntry.getValue()) {
                    String reason = metadata.isDirectory() ? "directory"
                            : PhotoFormats.exclusion(metadata.getPath(), metadata.getFilename());
                    if (reason != null) {
                        report.skip(metadata, reason);
                        continue;
                    }
                    try {
                        report.indexed(indexFile(metadata));
                    } catch (Exception e) {
                        report.error(metadata, "index-failed");
                        log.error("Failed to index photo {}", metadata.getId(), e);
                    }
                }
                refreshAlbums();
                log.info("Loaded Photo Library cache for storage owner {}: {} media items, {} albums",
                        owner.getUsername(), ownerCache.itemsById.size(), ownerCache.albumsById.size());
            } catch (Exception e) {
                log.error("Failed to load Photo Library cache for storage owner {}; continuing: {}",
                        owner.getUsername(), e.getMessage(), e);
            } finally {
                startupOwner.remove();
            }
        }
        log.info(report.summary());
    }

    private PhotoItem indexFile(Metadata meta) throws IOException {
        String filename = meta.getFilename();
        String storagePath = meta.getPath();
        String ext = PhotoFormats.extension(filename);
        MediaType mediaType = PhotoFormats.type(filename);
        if (meta.getId() == null || mediaType == null || PhotoFormats.exclusion(storagePath, filename) != null)
            throw new IOException("Missing media metadata");
        Path file = fileDiskStorageService.getFile(storagePath + filename, cache().owner.getUsername());
        if (!Files.isRegularFile(file)) throw new IOException("Missing media file");
        UUID id = meta.getId();
        PhotoCustomMetadata custom = cache().libraryData.getItemMetadata().getOrDefault(id.toString(), new PhotoCustomMetadata());

        // Extract metadata if needed
        LocalDateTime dateTaken = custom.getCustomDateTaken();
        Integer width = custom.getWidth();
        Integer height = custom.getHeight();
        String camera = custom.getCameraModel();
        Double duration = custom.getDurationSeconds();

        if (dateTaken == null || (mediaType == MediaType.PHOTO && width == null)) {
            var extracted = extractorService.extract(file.toFile(), mediaType);
            if (dateTaken == null) {
                dateTaken = extracted.dateTaken() != null ? extracted.dateTaken() : meta.getCreateDate();
                if (dateTaken == null) dateTaken = LocalDateTime.now();
            }
            if (width == null) width = extracted.width();
            if (height == null) height = extracted.height();
            if (camera == null) camera = extracted.cameraModel();
            if (duration == null) duration = extracted.durationSeconds();
        }

        Set<String> tags = new HashSet<>(custom.getTags());
        // Derive tag from parent folder name if not root
        String parentFolderName = file.getParent().getFileName().toString();
        if (!parentFolderName.equalsIgnoreCase(getPhotoLibraryRoot().getFileName().toString())) {
            tags.add(parentFolderName.trim());
        }

        PhotoItem item = PhotoItem.builder()
                .id(id)
                .filename(filename)
                .path(storagePath)
                .extension(ext)
                .mediaType(mediaType)
                .fileSize(meta.getFileSize() != null ? meta.getFileSize() : 0L)
                .width(width)
                .height(height)
                .dateTaken(dateTaken)
                .tags(tags)
                .favorite(Boolean.TRUE.equals(custom.getFavorite()))
                .description(custom.getDescription())
                .durationSeconds(duration)
                .cameraModel(camera)
                .build();

        cache().itemsById.put(id, item);
        return item;
    }

    private void loadLibraryData(String ownerUsername) {
        cache().albumsById.clear();
        try {
            Path file = fileDiskStorageService.getFile(getPhotoRelativePath() + "/library-data.json", ownerUsername);
            if (Files.exists(file)) {
                cache().libraryData = objectMapper.readValue(file.toFile(), PhotoLibraryData.class);
                if (cache().libraryData.getAlbums() != null) {
                    for (PhotoAlbum a : cache().libraryData.getAlbums()) {
                        cache().albumsById.put(a.getId(), a);
                    }
                }
            } else {
                cache().libraryData = new PhotoLibraryData();
            }
        } catch (Exception e) {
            log.error("Failed to load library-data.json for storage owner {}; initializing empty: {}",
                    ownerUsername, e.getMessage(), e);
            cache().libraryData = new PhotoLibraryData();
        }
    }

    public synchronized void saveLibraryData() {
        try {
            cache().libraryData.setAlbums(new ArrayList<>(cache().albumsById.values()));
            byte[] content = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(cache().libraryData);
            saveOrUpdateFile("library-data.json", content, "application/json", "Photo Library Config",
                    getPhotoRelativePath(), getPhotoLibraryRoot());
        } catch (Exception e) {
            log.error("Failed to persist library-data.json", e);
        }
    }

    private void saveOrUpdateFile(String filename, byte[] content, String contentType,
                                  String description, String storagePath, Path dir) {
        String cleanStoragePath = ensureStoragePathEndsWithSlash(storagePath);
        Metadata existingMeta = null;
        try {
            List<Metadata> found = fileDBStorageService.loadByPathAndFilename(cleanStoragePath, filename);
            if (!found.isEmpty()) existingMeta = found.get(0);
        } catch (Exception ignored) {}

        if (existingMeta != null) {
            Path targetFile = dir.resolve(filename);
            fileDiskStorageService.overwriteFile(targetFile, content);
            existingMeta.setFileSize((long) content.length);
            existingMeta.setModificationDate(LocalDateTime.now());
            fileServiceManager.updateMetadata(existingMeta);
        } else {
            try {
                Files.deleteIfExists(dir.resolve(filename));
            } catch (Exception ignored) {}
            BervanMockMultiPartFile mockFile = new BervanMockMultiPartFile(
                    filename, filename, contentType, new ByteArrayInputStream(content)
            );
            fileServiceManager.save(mockFile, description, cleanStoragePath);
        }
    }

    private void refreshAlbums() {
        for (PhotoAlbum album : cache().albumsById.values()) {
            int count = 0;
            UUID coverId = album.getCoverPhotoId();
            for (PhotoItem item : cache().itemsById.values()) {
                if (isItemInAlbum(item, album)) {
                    count++;
                    if (coverId == null && item.getMediaType() == MediaType.PHOTO) {
                        coverId = item.getId();
                    }
                }
            }
            album.setPhotoCount(count);
            if (album.getCoverPhotoId() == null) {
                album.setCoverPhotoId(coverId);
            }
        }
    }

    private boolean isItemInAlbum(PhotoItem item, PhotoAlbum album) {
        if (album.getPhotoIds() != null && album.getPhotoIds().contains(item.getId())) {
            return true;
        }
        if (album.getTags() != null && !album.getTags().isEmpty() && item.getTags() != null) {
            for (String t : album.getTags()) {
                if (item.getTags().stream().anyMatch(it -> it.equalsIgnoreCase(t))) {
                    return true;
                }
            }
        }
        return false;
    }

    // Public API query methods

    private Stream<PhotoItem> matchingPhotos(String albumId, PhotoTagFilter tags, MediaType mediaType,
                                             Boolean favorite, String query) {
        OwnerCache ownerCache = cache();
        PhotoAlbum album = (albumId != null && !albumId.isBlank()) ? ownerCache.albumsById.get(albumId) : null;
        String search = query == null ? "" : query.toLowerCase(Locale.ROOT);
        return ownerCache.itemsById.values().stream()
                .filter(item -> album == null || isItemInAlbum(item, album))
                .filter(item -> mediaType == null || item.getMediaType() == mediaType)
                .filter(item -> !Boolean.TRUE.equals(favorite) || item.isFavorite())
                .filter(item -> tags.matches(item.getTags()))
                .filter(item -> search.isBlank() || item.getFilename().toLowerCase(Locale.ROOT).contains(search)
                        || (item.getTags() != null && item.getTags().stream()
                        .anyMatch(tag -> tag.toLowerCase(Locale.ROOT).contains(search))));
    }

    public List<PhotoItem> getPhotos(String albumId, PhotoTagFilter tags, MediaType mediaType, Boolean favorite, String query) {
        return matchingPhotos(albumId, tags, mediaType, favorite, query)
                .sorted(Comparator.comparing(PhotoItem::getDateTaken, Comparator.nullsLast(Comparator.reverseOrder())))
                .collect(Collectors.toList());
    }

    public List<Integer> getPhotoYears(String albumId, PhotoTagFilter tags, MediaType mediaType, Boolean favorite, String query) {
        return matchingPhotos(albumId, tags, mediaType, favorite, query)
                .map(PhotoItem::getDateTaken)
                .filter(Objects::nonNull)
                .map(LocalDateTime::getYear)
                .distinct()
                .sorted(Comparator.reverseOrder())
                .collect(Collectors.toList());
    }

    public PhotoItem getPhotoById(UUID id) {
        return cache().itemsById.get(id);
    }

    public File getPhysicalFile(UUID id) {
        PhotoItem item = cache().itemsById.get(id);
        if (item == null) return null;
        return fileDiskStorageService.getFile(item.getPath() + item.getFilename(), cache().owner.getUsername()).toFile();
    }

    public byte[] preview(UUID id, File file) {
        return thumbnailService.preview(id, file);
    }

    public List<PhotoThumbnailResult> getThumbnails(List<UUID> ids) {
        OwnerCache ownerCache = cache();
        return ids.stream().distinct().limit(10).map(id -> {
            PhotoItem item = ownerCache.itemsById.get(id);
            if (item == null) return PhotoThumbnailResult.notFound(id);
            File source = fileDiskStorageService.getFile(item.getPath() + item.getFilename(), ownerCache.owner.getUsername()).toFile();
            return thumbnailService.getOrQueueThumbnail(id, source);
        }).toList();
    }

    public List<PhotoAlbum> getAlbums() {
        refreshAlbums();
        return new ArrayList<>(cache().albumsById.values());
    }

    public PhotoAlbum getAlbumById(String id) {
        refreshAlbums();
        return cache().albumsById.get(id);
    }

    public synchronized PhotoAlbum saveAlbum(PhotoAlbum album) {
        if (album.getId() == null || album.getId().isBlank()) {
            album.setId(UUID.randomUUID().toString());
            album.setCreatedAt(LocalDateTime.now());
        }
        cache().albumsById.put(album.getId(), album);
        saveLibraryData();
        refreshAlbums();
        return album;
    }

    public synchronized void deleteAlbum(String id) {
        if (cache().albumsById.remove(id) != null) {
            saveLibraryData();
        }
    }

    public Map<String, Long> getTagCounts() {
        Map<String, Long> counts = new HashMap<>();
        for (PhotoItem item : cache().itemsById.values()) {
            if (item.getTags() != null) {
                for (String t : item.getTags()) {
                    counts.put(t, counts.getOrDefault(t, 0L) + 1L);
                }
            }
        }
        return counts;
    }

    public synchronized PhotoItem updateTags(UUID id, Set<String> tags) {
        PhotoItem item = cache().itemsById.get(id);
        if (item == null) return null;
        item.setTags(tags);

        PhotoCustomMetadata custom = cache().libraryData.getItemMetadata().computeIfAbsent(id.toString(), k -> new PhotoCustomMetadata());
        custom.setTags(tags);
        saveLibraryData();
        refreshAlbums();
        return item;
    }

    public synchronized void batchUpdateTags(Set<UUID> ids, Set<String> addTags, Set<String> removeTags) {
        for (UUID id : ids) {
            PhotoItem item = cache().itemsById.get(id);
            if (item != null) {
                Set<String> current = new HashSet<>(item.getTags() != null ? item.getTags() : Set.of());
                if (addTags != null) current.addAll(addTags);
                if (removeTags != null) current.removeAll(removeTags);
                item.setTags(current);

                PhotoCustomMetadata custom = cache().libraryData.getItemMetadata().computeIfAbsent(id.toString(), k -> new PhotoCustomMetadata());
                custom.setTags(current);
            }
        }
        saveLibraryData();
        refreshAlbums();
    }

    public synchronized PhotoItem toggleFavorite(UUID id) {
        PhotoItem item = cache().itemsById.get(id);
        if (item == null) return null;
        boolean next = !item.isFavorite();
        item.setFavorite(next);

        PhotoCustomMetadata custom = cache().libraryData.getItemMetadata().computeIfAbsent(id.toString(), k -> new PhotoCustomMetadata());
        custom.setFavorite(next);
        saveLibraryData();
        return item;
    }

    public synchronized PhotoItem uploadPhoto(MultipartFile file, String subFolder, Set<String> initialTags) throws IOException {
        if (file == null || file.isEmpty() || file.getOriginalFilename() == null || file.getOriginalFilename().isBlank())
            throw new PhotoUploadException(HttpStatus.BAD_REQUEST, "Choose a nonempty file with a name.");
        String filename = sanitizeFileName(file.getOriginalFilename());
        if (subFolder != null && Arrays.stream(subFolder.replace('\\', '/').split("/"))
                .anyMatch(segment -> segment.equals("..") || segment.equals(".")))
            throw new PhotoUploadException(HttpStatus.BAD_REQUEST, "Invalid album folder.");
        String targetStorage = getPhotoRelativePath();
        if (subFolder != null && !subFolder.isBlank()) {
            targetStorage = ensureStoragePathEndsWithSlash(targetStorage + "/" + subFolder.trim());
        } else {
            targetStorage = ensureStoragePathEndsWithSlash(targetStorage);
        }

        String excluded = PhotoFormats.exclusion(targetStorage, filename);
        if (excluded != null) {
            log.warn("Photo upload rejected file={} extension={} reason={}", filename, PhotoFormats.extension(filename), excluded);
            throw new PhotoUploadException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "Unsupported format or internal library file. The file was not stored.");
        }
        UploadResponse uploadResponse;
        try (var stream = file.getInputStream()) {
            var upload = new BervanMockMultiPartFile(filename, filename, PhotoFormats.mime(filename), stream) {
                // Storage checks size after consuming the stream. Keep large videos out of the heap.
                @Override public long getSize() { return file.getSize(); }
            };
            uploadResponse = fileServiceManager.save(upload, "Uploaded via Photo Library", targetStorage);
        }
        PhotoItem created;
        try {
            if (uploadResponse == null || uploadResponse.getMetadata() == null) throw new IOException("Missing upload response");
            Metadata saved = uploadResponse.getMetadata().stream().filter(m -> !m.isDirectory()).findFirst()
                    .orElseThrow(() -> new IOException("No file metadata returned"));
            created = indexFile(saved);
        } catch (Exception e) {
            log.error("Photo upload indexing failed file={} extension={} reason=index-failed", filename, PhotoFormats.extension(filename), e);
            throw new PhotoUploadException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Indexing failed. Check storage and reload the library before retrying.");
        }

        if (initialTags != null && !initialTags.isEmpty()) {
            created.getTags().addAll(initialTags);
            PhotoCustomMetadata custom = cache().libraryData.getItemMetadata().computeIfAbsent(created.getId().toString(), k -> new PhotoCustomMetadata());
            custom.setTags(created.getTags());
            saveLibraryData();
        }

        refreshAlbums();
        return created;
    }

    public synchronized void deletePhoto(UUID id) {
        PhotoItem item = cache().itemsById.remove(id);
        if (item == null) return;

        cache().libraryData.getItemMetadata().remove(id.toString());
        for (PhotoAlbum a : cache().albumsById.values()) {
            if (a.getPhotoIds() != null) a.getPhotoIds().remove(id);
            if (id.equals(a.getCoverPhotoId())) a.setCoverPhotoId(null);
        }

        thumbnailService.evict(id);

        try {
            List<Metadata> found = fileDBStorageService.loadByPathAndFilename(item.getPath(), item.getFilename());
            for (Metadata m : found) {
                fileServiceManager.delete(m);
            }
        } catch (Exception e) {
            log.error("Failed to delete photo metadata from DB/disk: " + id, e);
        }

        saveLibraryData();
        refreshAlbums();
    }

    private String sanitizeFileName(String name) {
        return name.replaceAll("[^a-zA-Z0-9._\\-\\s]", "_").trim();
    }

    private static final class OwnerCache {
        private final User owner;
        private final Map<UUID, PhotoItem> itemsById = new ConcurrentHashMap<>();
        private final Map<String, PhotoAlbum> albumsById = new ConcurrentHashMap<>();
        private PhotoLibraryData libraryData = new PhotoLibraryData();

        private OwnerCache(User owner) {
            this.owner = owner;
        }
    }
}
