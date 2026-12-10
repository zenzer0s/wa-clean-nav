# WACleanNav

A lightweight, dependency-free **LSPosed / Vector (Xposed API 82+)** UI module for **WhatsApp** (`com.whatsapp`) that replaces the stock bottom navigation bar with a **Material 3 Expressive floating pill dock + circular companion FAB**, moves **Updates** & **Communities** to the 3-dots menu, and removes **Meta AI** home-screen clutter.

## Features

- **Material 3 Expressive Floating Pill Dock + Circular Companion FAB:**
  - Replaces WhatsApp's stock `WDSBottomBar` with a centered floating capsule showing **Chats** and **Calls** with crisp custom vector icons (filled when active, outline when inactive).
  - Active pill expands smoothly (`ValueAnimator` + M3 Fast Spatial `PathInterpolator`) to reveal the label; inactive pill collapses to icon-only, with press-scale, corner-morph, and haptic feedback.
  - Circular `56×56 dp` Companion FAB (`28 dp → 14 dp` on press) mirrors WhatsApp's live action button (**New Chat**, **New Call**, **Status**) while cleanly suppressing the duplicate stock FAB (`0×0` zero-measure).
  - Adapts automatically to Dark and Light themes.
- **Updates & Communities Moved to 3-Dots Menu:**
  - Adds **Updates** and **Communities** right at the top of the top-right 3-dots overflow menu so you can still open both screens in one tap.
  - Locks horizontal page swiping on `TabsPager` so you never accidentally swipe into Updates or Communities while keeping filter-chip scrolling working normally.
- **Meta AI Cleanup:**
  - Completely hides the floating **Meta AI** button (`ExtendedMiniFab` / `extended_mini_fab`) across scroll and tab animations.
  - Replaces `"Ask Meta AI or Search"` in the home search bar and search input hints with clean `"Search"`.
- **Scroll-Aware Auto-Hide Dock:**
  - Smoothly slides the floating dock out when scrolling down through chats and springs it back in when scrolling up.
  - Automatically hides during in-app Search and chat multi-select (`action_mode_bar`).
- **Anti-Revoke (Messages & Statuses):**
  - Blocks incoming **"Delete for everyone"** revokes for messages (including group admin revokes) and statuses in RAM, while letting your own deletes work normally.
  - Uses a built-in pure-Java **DEX anchor scanner** (`DexAnchorFinder`) cached per WhatsApp version — zero native `.so` dependencies, survives WhatsApp updates automatically.
  - Never opens or modifies `msgstore.db` — revoked IDs and timestamps are stored in an isolated private SQLite DB (`wacleannav_revoked.db`).
  - Marks kept messages with an italic `Deleted • ` prefix next to the message timestamp (tap the timestamp to see the exact deletion date/time).
- **Anti-View-Once:**
  - Dynamically locates WhatsApp's View-Once state interface (`INSERT_VIEW_ONCE_SQL` anchor) and keeps incoming View-Once photos, videos, and voice notes in unopened state (`0`) so you can reopen them repeatedly.
- **Allow Screenshots Everywhere:**
  - Strips `WindowManager.LayoutParams.FLAG_SECURE` (`Window.setFlags` / `addFlags`) and disables `SurfaceView.setSecure(true)` so screenshots and screen recordings work on View-Once media and profile pictures without black frames.

## Requirements

- Rooted Android device (Android 8.0+ / API 26+)
- **LSPosed** or **Vector** Xposed framework
- Official **WhatsApp** (`com.whatsapp`)

## Installation

1. Download the latest `wa-clean-nav.apk` from [Releases](../../releases).
2. Install the APK on your device.
3. Open **LSPosed / Vector Manager**, enable **WACleanNav**, and ensure **WhatsApp (`com.whatsapp`)** is enabled in its scope.
4. Force-stop and relaunch WhatsApp.

## Building from Source

Requires JDK 11+ and the Android SDK (`build-tools` and `platforms`). No Gradle wrapper needed:

```bash
export ANDROID_HOME=/path/to/Android/Sdk
./build.sh
```

The signed APK is output to `build/wa-clean-nav.apk`.
