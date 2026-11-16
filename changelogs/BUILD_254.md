# Build 254

## Find blocks / entities / tile entities
- **Map Options → Find Blocks / Entities…** Search for blocks (e.g. `diamond_ore, ancient_debris`), entities (`villager`, or a custom name) or tile entities (`chest`, or an item inside one: `diamond`). Terms are comma-separated, case-insensitive substrings; entities and tile entities are also matched against every text value in their data, so you can find a chest by its contents.
- Search **around the map centre** (radius 1–48 chunks) or **inside the selection**; blocks can be limited to a Y range. Several threads search nearest chunks first, with a progress dialog and Cancel. The nearest 3,000 results are kept.
- Results are ringed on the map and listed nearest first (tap one to jump to it and zoom in). *Last Find Results* reopens the list; *Clear Find Results* removes the rings.

## Fill / Replace blocks in the selection
- New chunk-menu entry when a selection exists: **🧱 Selection: Fill / Replace Blocks…** (selections up to 512 × 512).
- Modes: replace a specific block, replace all non-air blocks, fill air only, fill everything. Choose the new block and a Y range.
- **Preview first:** it counts the matching blocks and asks before changing anything. New blocks get default block states (same as the single-block editor). The stored height map is kept in step when blocks become or stop being air. Missing (all-air) sections are created when you fill air.

## Move / delete entities from the map
- **Long-press an entity icon** (below 34× zoom): Open LevelDB record, **Move…** (tap the new spot, then confirm/adjust X, Y, Z; "Set Y to the surface here" is available) or **Delete entity**. The per-chunk entity index is updated, including moves into another chunk. Paintings / item frames (attached to blocks) can't be moved this way. A normal tap still opens the record.

## Undo / redo history now survives closing the map
- All the edits above plus map block edits share one **on-disk** undo history per world (up to 100 edits / 512 MB): *Undo Last Edit* / *Redo Last Edit* in Map Options and the ↶ / ↷ buttons in the block dialog. It is checked before undoing: if something else changed the same data after your edit you are asked first.

## Under the hood
- The undo, area-edit, entity-edit and search engines are plain Kotlin and were tested outside the app: replace/fill counts and results, height-map updates, undo/redo byte-for-byte, history persistence across a reopened store, entity move across chunks, entity delete, block and entity search.

## Validation
- The engines were compiled and tested outside the app; the dialogs and map code are source-checked only. Not compiled as a whole; run the GitHub Actions build and test on device.
