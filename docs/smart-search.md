# Smart search (חיפוש חכם)

Semantic photo search by content, in Hebrew or English, fully on-device.
Added in this fork in version 1.14.3-swipe4; since 1.14.3-swipe5 the model
is bundled in the APK and the app uses no network at runtime.

## How it works

- Model: CLIP ViT-B/32 (OpenAI), ONNX export by Xenova / Hugging Face
  (`Xenova/clip-vit-base-patch32`, quantized q4f16 vision + text encoders).
- The model files are bundled in the APK as `assets/smart_model/`. At build
  time the `downloadSmartModel` Gradle task downloads them from the official
  Hugging Face repository, verifies pinned SHA-256 checksums (a mismatch
  fails the build) and writes them to `app/build/generated/smartModel/`;
  they are never committed to git. A `LICENSE.txt` with MIT attribution
  ships next to them in the APK.
- On first use the app extracts the bundled model to internal storage
  (`filesDir/smart_model/`) with `.part` files, size + SHA-256 verification
  and a free-space check (~130 MB needed). This is a one-time local
  preparation step; no internet is involved.
- Fallback: the smart-search screen also offers "Import model from ZIP
  file". The ZIP must contain the four model files (`vision_model.onnx`,
  `text_model.onnx`, `vocab.json`, `merges.txt`) at its root or inside a
  `smart_model/` folder; each file is verified by size + SHA-256 before use.
- Photos are indexed in the background with WorkManager
  (`SmartIndexer.kt`): newest first, bounded runs chained together,
  pause/resume persisted, already-indexed photos skipped by MediaStore ID.
  Only small thumbnails are decoded. Search works on the indexed subset
  while indexing continues; new photos are picked up automatically.
- Embeddings (512-dim, fp16) are stored in a local SQLite database
  (`SmartIndexDb.kt`), roughly 1 KB per photo.
- Hebrew queries are expanded into several English prompts by a built-in
  dictionary (`HebrewQueryExpander.kt`), e.g. "משפחה על החוף" ->
  "a family on the beach". English queries work directly.

## Privacy

Photos and queries never leave the device. The app has no network use at
runtime and does not declare the `INTERNET` permission (removed in
1.14.3-swipe5; it existed only for the old one-time model download).
`ACCESS_NETWORK_STATE` from upstream is kept.

## Licenses

- CLIP model weights: MIT (OpenAI).
- ONNX export: Xenova / Hugging Face, same MIT terms.
- ONNX Runtime: MIT (Microsoft).
- This app remains GPL-3.0; MIT components are compatible with GPL-3.0.
