package com.bervan.photolibrary.controller;

import com.bervan.photolibrary.model.PhotoAlbum;
import com.bervan.photolibrary.model.PhotoItem;
import com.bervan.photolibrary.model.PhotoTagFilter;
import com.bervan.photolibrary.service.PhotoStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PhotoDownloadTest {
    private final PhotoStorageService storage = mock(PhotoStorageService.class);
    private final PhotoLibraryApiController controller = new PhotoLibraryApiController(storage);

    @Test
    void albumAndSelectionPreserveEntryOrderAndResolveNameCollisions(@TempDir Path temp) throws IOException {
        var ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        for (int i = 0; i < ids.size(); i++) {
            if (i == 1) continue;
            var folder = Files.createDirectory(temp.resolve("item-" + i));
            var file = Files.write(folder.resolve("photo.jpg"), new byte[]{(byte) i});
            when(storage.getPhysicalFile(ids.get(i))).thenReturn(file.toFile());
        }
        var selection = new MockHttpServletResponse();
        controller.downloadZip(ids, selection);
        assertTrue(selection.getHeader("Content-Disposition").startsWith("attachment; filename=\"photos_"));
        assertArchive(selection);

        when(storage.getAlbumById("album")).thenReturn(PhotoAlbum.builder().name("A / B").build());
        when(storage.getPhotos(eq("album"), any(PhotoTagFilter.class), isNull(), isNull(), isNull()))
                .thenReturn(ids.stream().map(id -> PhotoItem.builder().id(id).build()).toList());
        var album = new MockHttpServletResponse();
        controller.downloadAlbumZip("album", album);
        assertEquals("attachment; filename=\"A___B.zip\"", album.getHeader("Content-Disposition"));
        assertArchive(album);
    }

    private void assertArchive(MockHttpServletResponse response) throws IOException {
        assertEquals("application/zip", response.getContentType());
        try (var zip = new ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            var names = new ArrayList<String>();
            for (int i : List.of(0, 2, 3)) {
                names.add(zip.getNextEntry().getName());
                assertArrayEquals(new byte[]{(byte) i}, zip.readAllBytes());
            }
            assertEquals(List.of("photo.jpg", "1_photo.jpg", "2_photo.jpg"), names);
            assertNull(zip.getNextEntry());
        }
    }

    @Test
    void missingAlbumReturnsNotFoundWithoutCreatingAnArchive() throws IOException {
        var response = new MockHttpServletResponse();
        controller.downloadAlbumZip("unknown", response);
        assertEquals(404, response.getStatus());
        assertEquals(0, response.getContentAsByteArray().length);
    }
}
