# PinHideAds

A lightweight, dependency-free **LSPosed / Vector (Xposed API 82+)** module that removes ads from the official **Pinterest** Android app (`com.pinterest`) without leaving blank gaps in the staggered pin grid.

## Features

- **In-Process 3P Ad & Tracker Blocking:** Blocks third-party ad and attribution hosts (`doubleclick.net`, `googlesyndication.com`, `googleadservices.com`, `adservice.google.*`, `imasdk.googleapis.com`, `amazon-adsystem.com`, `an.facebook.com`, `ads.facebook.com`, `appsflyer.com`, `appsflyersdk.com`, `app-measurement.com`) inside `com.pinterest` across `InetAddress`, `URL.openConnection`, and `WebView`—without modifying system `/etc/hosts` or affecting other apps.
- **Data-Layer Feed Filtering:** Hooks `DynamicFeed`, `Feed`, `PinDeserializer`, and `MixedModelDeserializer` to strip promoted and third-party ad models via runtime `@SerializedName` metadata (`is_promoted`, `is_third_party_ad`, `is_active_ad`, `is_cpc_ad`, `ad_data`, `promoter`, `advertiser_id`, etc.) before they reach the grid.
- **Pin-Model & Zero-Measure UI Fallback:** Inspects the underlying Pin model attached to `pin_rep_id` across Home, Search, and Related Pins (`More to explore`) and collapses any remaining ad containers (`NativeAdView`, `AdView`, `IconAdView`, `SingleColumnCarouselPinView`, promoted `PinVideoRep`) with a `(0, 0)` `onMeasure` override so Pinterest's staggered grid packs cleanly with zero blank gaps.
- **Full-Screen Interstitial Auto-Skip:** Automatically hides `InterstitialOverlayBody` overlays and triggers `interstitial_overlay_continue`, and closes standalone GMA `AdActivity` screens.

## Requirements

- Rooted Android device (Android 8.0+ / API 26+)
- **LSPosed** or **Vector** Xposed framework
- Official **Pinterest** app (`com.pinterest`)

## Installation

1. Download the latest `pin-hide-ads.apk` from [Releases](../../releases).
2. Install the APK on your device.
3. Open **LSPosed / Vector Manager**, enable **PinHideAds**, and confirm **Pinterest (`com.pinterest`)** is checked in its scope.
4. Force-stop and relaunch Pinterest.

## Building from Source

Requires JDK 11+ and the Android SDK (`build-tools` and `platforms`). No Gradle wrapper needed:

```bash
export ANDROID_HOME=/path/to/Android/Sdk
./build.sh
```

The signed APK is output to `build/pin-hide-ads.apk`.
