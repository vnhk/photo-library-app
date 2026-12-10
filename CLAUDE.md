# Photo Library — Project Notes

## Startup and cache ownership
- Photo discovery uses `StartupMetadataLoader` with the configured `photo-library.file-storage-relative-path`; startup does not enumerate directories or create metadata.
- Metadata is loaded from the database without filtering `owners`, in pages of 1000, and grouped by `storageOwner`.
- `PhotoStorageService` keeps items, albums, and `library-data.json` state in a separate cache per storage owner. Physical reads use that owner's disk root.
- A metadata row without `storageOwner`, or whose physical file is missing, is logged as an error and skipped so other records and owners still load.
- Sharing checks through `owners` are handled separately from this startup cache; do not infer a storage root from the logged-in user.
