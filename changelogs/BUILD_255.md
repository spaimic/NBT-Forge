# Build 255

## New name and icon: NBTForge
- The app is now called **NBTForge** (launcher label and the two in-app messages that used the old name).
- **App icon:** the new logo is the launcher icon. It is an adaptive icon (dark green background + the logo scaled into the safe zone so nothing is cut off by round, squircle or rounded-square launcher masks), with a **themed monochrome** layer for Android 13+ "themed icons", plus a regular PNG fallback.
- The README now shows the logo and the new name. A 512 px copy of the logo is stored at `app/src/main/ic_launcher-playstore.png`.
- The package id stays `com.spaimic.nbttool` on purpose: changing it would make Android treat NBTForge as a different app instead of updating your installed one, and existing app data would not carry over.

## Validation
- Source-level checks only. Not compiled; run the GitHub Actions build and install it. Launchers sometimes keep the old icon for a moment after an update.
