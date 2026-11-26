# Sticker Maker (Android → WhatsApp)

## Build the APK
1. Install Android Studio (https://developer.android.com/studio).
2. File > Open > select this folder. Let Gradle sync finish.
3. Build > Build Bundle(s) / APK(s) > Build APK(s).
   Output: app/build/outputs/apk/debug/app-debug.apk
4. Copy to your phone and install (allow "install unknown apps").

## Use
Create a pack, choose **static** or **GIF**, then select many files at once and tap
**Add to WhatsApp**. Packs need 3–30 stickers.

WhatsApp does not allow static and animated stickers in the same pack, so the type is
fixed when the pack is created. Animated packs get a **GIF** badge in the app.

| Pack type | Input | Output (WhatsApp rules) |
| --- | --- | --- |
| Static | PNG, JPG, WebP | 512×512 WebP, ≤ 100 KB each |
| GIF | animated GIF | 512×512 animated WebP, ≤ 500 KB each, ≤ 10 s |

The tray icon is generated automatically as a 96×96 PNG (< 50 KB).

## Animated stickers
WhatsApp needs animated WebP, which Android cannot encode directly. The app decodes the
GIF with Glide's GIF decoder, converts every frame to 512×512, and wraps Android's own
WebP frame bitstreams in the WebP animation container (`VP8X` + `ANIM` + `ANMF`).
If a GIF is too heavy, frames are dropped (keeping the original timing) and quality is
lowered until the sticker fits WhatsApp's 500 KB limit.
