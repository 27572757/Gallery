# Smart search (חיפוש חכם)

Semantic photo search by content, in Hebrew or English, fully on-device.
Added in this fork in version 1.14.3-swipe4.

## How it works

- Model: CLIP ViT-B/32 (OpenAI), ONNX export by Xenova / Hugging Face
  (`Xenova/clip-vit-base-patch32`, quantized q4f16 vision + text encoders).
- The model files are downloaded once, on first use, from Hugging Face and
  verified by pinned SHA-256 checksums (`SmartModel.kt`). They are not
  bundled in the APK.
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

Photos and queries never leave the device. The only network use is the
one-time model download. The `INTERNET` permission was added for that
download alone.

## Licenses

- CLIP model weights: MIT (OpenAI).
- ONNX export: Xenova / Hugging Face, same MIT terms.
- ONNX Runtime: MIT (Microsoft).
- This app remains GPL-3.0; MIT components are compatible with GPL-3.0.
