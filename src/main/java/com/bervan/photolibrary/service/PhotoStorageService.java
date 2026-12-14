package com.bervan.photolibrary.service;

import com.bervan.filestorage.model.BervanMockMultiPartFile;
import com.bervan.filestorage.model.Metadata;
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

    private static final Set<String> PHOTO_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "tiff"
    );
    private static final Set<String> VIDEO_EXTENSIONS = Set.of(
            "mp4", "mov", "webm", "mkv", "avi", "m4v"
    );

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

    private boolean isThumbnailStoragePath(String path) {
        if (path == null) return false;
        // Thumbnails are internal cache files and must not appear as library media.
        return Arrays.stream(path.replace('\\', '/').split("/"))
                .anyMatch(segment -> ".thumbnails".equalsIgnoreCase(segment));
    }

    public synchronized void reloadLibrary() {
        log.info("Loading Photo Library metadata from database: {}", getPhotoRelativePath());
        cachesByOwner.clear();
        Map<User, List<Metadata>> grouped = startupMetadataLoader.load(getPhotoRelativePath());
        for (Map.Entry<User, List<Metadata>> ownerEntry : grouped.entrySet()) {
            User owner = ownerEntry.getKey();
            startupOwner.set(owner);
            try {
                OwnerCache ownerCache = cache();
                loadLibraryData(owner.getUsername());
                for (Metadata metadata : ownerEntry.getValue()) {
                    if (metadata.isDirectory()
                            || "library-data.json".equalsIgnoreCase(metadata.getFilename())
                            || isThumbnailStoragePath(metadata.getPath())) continue;
                    // AppleDouble sidecars store macOS metadata, not image or video content.
                    if (metadata.getFilename() != null && metadata.getFilename().startsWith("._")) {
                        continue;
                    }
                    String extension = getExtension(metadata.getFilename()).toLowerCase();
                    if (!PHOTO_EXTENSIONS.contains(extension) && !VIDEO_EXTENSIONS.contains(extension)) continue;
                    try {
                        Path physicalFile = fileDiskStorageService.getFile(
                                metadata.getPath() + metadata.getFilename(), owner.getUsername());
                        indexFile(physicalFile, metadata.getPath(), metadata);
                    } catch (Exception e) {
                        log.error("Skipping photo metadata {} for storage owner {}: {}", metadata.getId(), owner.getUsername(), e.getMessage(), e);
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
    }

    private void indexFile(Path file, String storagePath) {
        if (isThumbnailStoragePath(storagePath)) return;
        String filename = file.getFileName().toString();
        if (filename.startsWith("._")) return;
        String ext = getExtension(filename).toLowerCase();

        MediaType mediaType = null;
        if (PHOTO_EXTENSIONS.contains(ext)) {
            mediaType = MediaType.PHOTO;
        } else if (VIDEO_EXTENSIONS.contains(ext)) {
            mediaType = MediaType.VIDEO;
        }
        if (mediaType == null) return;

        Metadata meta = ensureFileMetadata(storagePath, filename, ext, file);
        if (meta == null || meta.getId() == null) return;
        indexFile(file, storagePath, meta);
    }

    private void indexFile(Path file, String storagePath, Metadata meta) {
        if (isThumbnailStoragePath(storagePath)) return;
        String filename = meta.getFilename();
        if (filename != null && filename.startsWith("._")) return;
        String ext = getExtension(filename).toLowerCase();
        MediaType mediaType = PHOTO_EXTENSIONS.contains(ext) ? MediaType.PHOTO
                : VIDEO_EXTENSIONS.contains(ext) ? MediaType.VIDEO : null;
        if (mediaType == null || meta.getId() == null) return;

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
    }

    private Metadata ensureFileMetadata(String storagePath, String filename, String ext, Path file) {
        String cleanPath = ensureStoragePathEndsWithSlash(storagePath);
        try {
            List<Metadata> found = fileDBStorageService.loadByPathAndFilename(cleanPath, filename);
            if (!found.isEmpty()) {
                return found.get(0);
            }
            long size = Files.size(file);
            Metadata m = new Metadata(UUID.randomUUID(), cleanPath, filename, ext, false);
            m.setFileSize(size);
            m.setCreateDate(LocalDateTime.now());
            m.setModificationDate(LocalDateTime.now());
            return fileDBStorageService.store(m);
        } catch (Exception e) {
            log.warn("Could not check/create metadata for {}{}: {}", cleanPath, filename, e.getMessage());
            return null;
        }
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

    public List<PhotoItem> getPhotos(String albumId, String tag, MediaType mediaType, Boolean favorite, String query) {
        PhotoAlbum album = (albumId != null && !albumId.isBlank()) ? cache().albumsById.get(albumId) : null;

        return cache().itemsById.values().stream()
                .filter(item -> {
                    if (album != null && !isItemInAlbum(item, album)) return false;
                    if (tag != null && !tag.isBlank()) {
                        if (item.getTags() == null || item.getTags().stream().noneMatch(t -> t.equalsIgnoreCase(tag))) {
                            return false;
                        }
                    }
                    if (mediaType != null && item.getMediaType() != mediaType) return false;
                    if (Boolean.TRUE.equals(favorite) && !item.isFavorite()) return false;
                    if (query != null && !query.isBlank()) {
                        String q = query.toLowerCase();
                        boolean matchName = item.getFilename().toLowerCase().contains(q);
                        boolean matchTag = item.getTags() != null && item.getTags().stream().anyMatch(t -> t.toLowerCase().contains(q));
                        if (!matchName && !matchTag) return false;
                    }
                    return true;
                })
                .sorted(Comparator.comparing(PhotoItem::getDateTaken, Comparator.nullsLast(Comparator.reverseOrder())))
                .collect(Collectors.toList());
    }

    public List<Integer> getPhotoYears(String albumId, String tag, MediaType mediaType, Boolean favorite, String query) {
        PhotoAlbum album = (albumId != null && !albumId.isBlank()) ? cache().albumsById.get(albumId) : null;

        return cache().itemsById.values().stream()
                .filter(item -> {
                    if (album != null && !isItemInAlbum(item, album)) return false;
                    if (tag != null && !tag.isBlank()
                            && (item.getTags() == null || item.getTags().stream().noneMatch(t -> t.equalsIgnoreCase(tag)))) return false;
                    if (mediaType != null && item.getMediaType() != mediaType) return false;
                    if (Boolean.TRUE.equals(favorite) && !item.isFavorite()) return false;
                    if (query != null && !query.isBlank()) {
                        String q = query.toLowerCase();
                        boolean matchName = item.getFilename().toLowerCase().contains(q);
                        boolean matchTag = item.getTags() != null && item.getTags().stream().anyMatch(t -> t.toLowerCase().contains(q));
                        if (!matchName && !matchTag) return false;
                    }
                    return true;
                })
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
        String targetStorage = getPhotoRelativePath();
        if (subFolder != null && !subFolder.isBlank()) {
            targetStorage = ensureStoragePathEndsWithSlash(targetStorage + "/" + subFolder.trim());
        } else {
            targetStorage = ensureStoragePathEndsWithSlash(targetStorage);
        }

        String filename = sanitizeFileName(file.getOriginalFilename());
        BervanMockMultiPartFile mockFile = new BervanMockMultiPartFile(
                filename, filename, file.getContentType(), new ByteArrayInputStream(file.getBytes())
        );

        var uploadResponse = fileServiceManager.save(mockFile, "Uploaded via Photo Library", targetStorage);
        if (uploadResponse == null || uploadResponse.getMetadata() == null || uploadResponse.getMetadata().isEmpty()) {
            throw new IOException("Failed to save file via FileServiceManager");
        }

        Metadata savedMeta = uploadResponse.getMetadata().get(0);
        Path physicalPath = fileDiskStorageService.getFile(savedMeta.getPath() + savedMeta.getFilename());

        indexFile(physicalPath, savedMeta.getPath());
        PhotoItem created = cache().itemsById.get(savedMeta.getId());

        if (created != null && initialTags != null && !initialTags.isEmpty()) {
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

    private String getExtension(String filename) {
        int idx = filename.lastIndexOf('.');
        return idx >= 0 ? filename.substring(idx + 1) : "";
    }

    private String sanitizeFileName(String name) {
        if (name == null || name.isBlank()) return "photo_" + System.currentTimeMillis() + ".jpg";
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
