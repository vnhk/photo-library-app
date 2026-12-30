# Photo Library — Project Notes

## Startup and cache ownership
- Photo discovery uses `StartupMetadataLoader` with the configured `photo-library.file-storage-relative-path`; startup does not enumerate directories or create metadata.
- Metadata is loaded from the database without filtering `owners`, in pages of 1000, and grouped by `storageOwner`.
- `PhotoStorageService` keeps items, albums, and `library-data.json` state in a separate cache per storage owner. Physical reads use that owner's disk root.
- A metadata row without `storageOwner`, or whose physical file is missing, is logged as an error and skipped so other records and owners still load.
- Sharing checks through `owners` are handled separately from this startup cache; do not infer a storage root from the logged-in user.

## Imports and diagnostics
- `PhotoFormats` defines the case-insensitive extensions, MIME types and media categories. The upload pickers read `GET /api/photos/formats`. Use the metadata ID and filename returned by storage because storage may rename duplicate files.
- The upload endpoint rejects empty files with HTTP 400 and unsupported or internal files with 415. A 422 on upload means indexing failed. Check storage and reload the library before retrying since the original may already exist.
- Each reload emits a `Photo index examined=` summary at INFO. The total includes indexed photos, indexed videos, skipped records and errors. The two maps group indexed files by extension and exclusions by reason and extension. Search for `Photo index skip` and the metadata ID for individual records. Directories, thumbnails, library data and AppleDouble sidecars are logged at DEBUG, unsupported formats at WARN and missing owners, disk or indexing errors at ERROR.

## Previews and deployment checks
- Indexing does not depend on decoder availability. `GET /api/photos/{id}/file?preview=true` requests a JPEG still. A 422 on this request means the preview is unavailable. The item stays in the library and `download=true` always returns the original. A rejected thumbnail with no retry delay ends polling for that item.
- Previews use Java ImageIO, FFmpeg and, for DNG, RAW, CR2 and NEF, dcraw. Camera model, compression and container support vary by decoder build. A video that cannot play in the browser can still show a single frame.
- Rebuild the runtime image after changing decoder packages. On the deployed server, check the `Photo preview decoder probe` startup line for FFmpeg, AV1, HEVC, TIFF and the camera tool. This checks advertised capabilities only. Verify representative AVIF, HEIF, camera and video files by opening previews, downloading originals, comparing bytes and reloading the library. Review the index summary separately from `Preview unavailable` and `Thumbnail unavailable` warnings.
