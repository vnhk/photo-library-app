package com.bervan.photolibrary.service;

import com.bervan.common.user.User;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.model.UploadResponse;
import com.bervan.filestorage.service.*;
import com.bervan.photolibrary.controller.PhotoLibraryApiController;
import com.bervan.photolibrary.model.MediaType;
import com.bervan.photolibrary.model.PhotoItem;
import com.bervan.photolibrary.model.PhotoTagFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PhotoImportTest {
    private final FileServiceManager files = mock(FileServiceManager.class);
    private final FileDiskStorageService disk = mock(FileDiskStorageService.class);
    private final FileStorageOwnerService owners = mock(FileStorageOwnerService.class);
    private final StartupMetadataLoader loader = mock(StartupMetadataLoader.class);
    private final PhotoThumbnailService thumbnails = mock(PhotoThumbnailService.class);
    private final PhotoStorageService storage = new PhotoStorageService(files, disk,
            mock(FileDBStorageService.class), thumbnails, new PhotoMetadataExtractorService(), owners, loader);
    private final PhotoLibraryApiController controller = new PhotoLibraryApiController(storage);
    private final User owner = new User();
    @TempDir Path temp;

    @BeforeEach void setup() {
        owner.setId(UUID.randomUUID());
        owner.setUsername("owner");
        when(owners.currentUser()).thenReturn(owner);
        when(disk.getFile(anyString(), eq("owner"))).thenAnswer(call ->
                temp.resolve(call.<String>getArgument(0).substring(1)));
    }

    private Metadata entry(String name) {
        return new Metadata(UUID.randomUUID(), "/Photo Library/", name, PhotoFormats.extension(name), false);
    }

    @Test void mixedCaseFormatsAreConsistentAcrossTheCatalog() {
        for (String extension : controller.acceptedExtensions()) {
            String name = "test." + extension.toUpperCase(Locale.ROOT);
            assertNotNull(PhotoFormats.type(name));
            assertNull(PhotoFormats.exclusion("/", name));
            assertNotEquals("application/octet-stream", PhotoFormats.mime(name));
        }
        assertEquals("image/heif", PhotoFormats.mime("photo.HiF"));
        assertEquals("image/tiff", PhotoFormats.mime("photo.TiF"));
        assertEquals("image/avif", PhotoFormats.mime("photo.AVIF"));
        for (String ext : List.of("cr2", "dng", "raw", "nef")) assertTrue(PhotoFormats.cameraRaw("x." + ext));
        assertEquals(MediaType.VIDEO, PhotoFormats.type("clip.M2TS"));
        assertNull(PhotoFormats.type("README"));
        assertNull(PhotoFormats.type(null));
    }

    @Test void acceptedUploadUsesSavedIdentityAndRemainsVisibleAfterReload() throws Exception {
        var saved = entry("scan(1).TiF");
        var root = Files.createDirectory(temp.resolve("Photo Library"));
        var file = root.resolve(saved.getFilename());
        assertTrue(ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB), "tiff", file.toFile()));
        byte[] source = Files.readAllBytes(file);
        when(files.save(any(), anyString(), eq("/Photo Library/")))
                .thenReturn(new UploadResponse(List.of(saved), LocalDateTime.now()));
        var response = controller.uploadPhoto(new MockMultipartFile("file", "scan.TiF", null, source), null, null);
        assertEquals(200, response.getStatusCode().value());
        var item = assertInstanceOf(PhotoItem.class, response.getBody());
        assertEquals(saved.getId(), item.getId());
        assertEquals(12, item.getWidth());
        when(loader.load(eq("/Photo Library"), any())).thenReturn(Map.of(owner,
                List.of(entry("._scan.tif"), entry("library-data.json"), entry("bad.xyz"), saved)));
        storage.reloadLibrary();
        assertEquals("tif", storage.getPhotoById(saved.getId()).getExtension());
        assertEquals(List.of("scan(1).TiF"), storage.getPhotos(null, new PhotoTagFilter(null, PhotoTagFilter.Match.ALL), null, null, null)
                .stream().map(PhotoItem::getFilename).toList());
        var renderer = new PhotoPreview("missing-ffmpeg", "missing-dcraw");
        byte[] jpeg = renderer.jpeg(file.toFile(), 8);
        assertEquals(8, ImageIO.read(new java.io.ByteArrayInputStream(jpeg)).getWidth());
        when(thumbnails.preview(saved.getId(), file.toFile())).thenReturn(jpeg);
        var preview = controller.getFile(saved.getId(), null, false, true);
        assertEquals("image/jpeg", preview.getHeaders().getContentType().toString());
        var original = controller.getFile(saved.getId(), null, true, true);
        assertEquals("image/tiff", original.getHeaders().getContentType().toString());
        var output = new ByteArrayOutputStream();
        original.getBody().writeTo(output);
        assertArrayEquals(source, output.toByteArray());
        assertArrayEquals(source, Files.readAllBytes(file));
    }

    @Test void streamsVideoToStorageWithTheSanitizedNameAndSize() throws Exception {
        var saved = entry("clip_1.MkV");
        var path = Files.createDirectory(temp.resolve("Photo Library")).resolve(saved.getFilename());
        byte[] source = { 1, 2, 3 };
        var incoming = new MockMultipartFile("file", "clip#1.MkV", null, source) {
            @Override public byte[] getBytes() { throw new AssertionError("Upload must use the stream"); }
        };
        when(files.save(any(), anyString(), eq("/Photo Library/"))).thenAnswer(call -> {
            MultipartFile upload = call.getArgument(0);
            assertEquals(saved.getFilename(), upload.getOriginalFilename());
            assertEquals("video/x-matroska", upload.getContentType());
            try (var stream = upload.getInputStream()) {
                Files.copy(stream, path);
            }
            assertEquals(source.length, upload.getSize());
            return new UploadResponse(List.of(saved), LocalDateTime.now());
        });
        var item = storage.uploadPhoto(incoming, null, null);
        assertEquals(MediaType.VIDEO, item.getMediaType());
        assertArrayEquals(source, Files.readAllBytes(path));
    }

    @Test void rejectUnsupportedBeforeStorageAndReportIndexFailureAfterSaving() {
        for (String name : List.of("notes.txt", "._photo.heic", "library-data.json")) {
            var response = controller.uploadPhoto(new MockMultipartFile("file", name, null, new byte[]{1}), null, null);
            assertEquals(415, response.getStatusCode().value());
        }
        verifyNoInteractions(files);
        var missing = entry("missing.NEF");
        when(files.save(any(), anyString(), anyString())).thenReturn(new UploadResponse(List.of(missing), LocalDateTime.now()));
        var failed = controller.uploadPhoto(new MockMultipartFile("file", "missing.NEF", null, new byte[]{1}), null, null);
        assertEquals(422, failed.getStatusCode().value());
        assertNull(storage.getPhotoById(missing.getId()));
        verify(files, never()).delete(any(Metadata.class));
    }

    @Test void missingDecoderKeepsCameraFileIndexedAndDownloadable() throws IOException {
        var raw = entry("original.CR2");
        var path = Files.write(Files.createDirectory(temp.resolve("Photo Library")).resolve(raw.getFilename()), new byte[]{1,2});
        when(loader.load(eq("/Photo Library"), any())).thenReturn(Map.of(owner, List.of(raw)));
        storage.reloadLibrary();
        assertNull(new PhotoPreview("missing-ffmpeg", "missing-dcraw").jpeg(path.toFile(), 420));
        assertEquals(422, controller.getFile(raw.getId(), null, false, true).getStatusCode().value());
        assertEquals(200, controller.getFile(raw.getId(), null, true, false).getStatusCode().value());
        assertNotNull(storage.getPhotoById(raw.getId()));
    }

    @Test void diagnosticTotalsSeparateSkippedRowsFromFailuresAndIndexedFormats() {
        var report = new PhotoLoadReport();
        report.indexed(PhotoItem.builder().extension("tif").mediaType(MediaType.PHOTO).build());
        report.indexed(PhotoItem.builder().extension("mkv").mediaType(MediaType.VIDEO).build());
        report.skip(entry("folder"), "directory");
        report.skip(entry("._shot.heic"), PhotoFormats.exclusion("/", "._shot.heic"));
        report.skip(entry("thumb.jpg"), PhotoFormats.exclusion("/.thumbnails/", "thumb.jpg"));
        report.skip(entry("video.dat"), PhotoFormats.exclusion("/", "video.dat"));
        report.skip(entry("library-data.json"), PhotoFormats.exclusion("/", "library-data.json"));
        report.error(entry("absent.raw"), "missing-file");
        assertTrue(report.summary().contains("examined=8 photos=1 videos=1 skipped=5 errors=1"));
        assertTrue(report.summary().contains("unsupported-format/dat=1"));
        assertTrue(report.summary().contains("indexedByFormat={mkv=1, tif=1}"));
    }
}
