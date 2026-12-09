# ChartDrop

**Download Clone Hero charts straight onto your Android device, with no PC needed.**

ChartDrop searches the [Chorus Encore](https://www.enchor.us/) chart library (the same ~100k-chart database the desktop app [Bridge](https://github.com/Geomitron/Bridge) uses) and saves charts as `.sng` files directly into Clone Hero's Android songs folder:

```
Internal storage / Documents / Clone Hero / Songs
```

After downloading, open Clone Hero and run **Settings → Scan Songs**.

## Features

- Search by song, artist, album or charter, and filter by instrument and difficulty
- Album art, song length, per-part difficulty and charter shown for every result
- One-tap downloads with progress; installed charts are marked with ✓
- Library view to see and delete charts already on the device
- **Play** button to launch Clone Hero
- Works with a controller, for handhelds like the AYN Thor, Retroid and Odin:
  - D-pad to move, **A** to download
  - **Y** to jump to the search box
  - **X** to toggle between Library and Results
- Tiny (~40 KB), with no ads, analytics or third-party libraries

## Install

1. Download the latest `ChartDrop-*.apk` from [Releases](../../releases) and install it (allow installs from unknown sources).
2. Open ChartDrop and tap the banner to grant **All files access**. Android requires this to write into `Documents/Clone Hero`, a folder another app (Clone Hero) created.
3. Search, download, then **Scan Songs** in Clone Hero.

Requires Android 8.0+. Tested on Clone Hero v1.1 for Android.

> Clone Hero v1.0 and earlier used `Internal storage / Clone Hero / Songs` instead. v1.1+ is supported.

## Build

```sh
# JDK 17–21 and the Android SDK (platform 35)
./gradlew assembleRelease   # signed if keystore.properties exists, unsigned otherwise
./gradlew assembleDebug
```

`keystore.properties` (git-ignored) is optional:

```
storeFile=/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

## Credits

- Charts and search API: [Chorus Encore](https://www.enchor.us/). All charts belong to their charters.
- Inspired by [Bridge](https://github.com/Geomitron/Bridge) by Geomitron.
- Not affiliated with Clone Hero, Chorus Encore or Bridge.

## License

MIT
