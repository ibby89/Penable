# Penable

Handwritten notes for Android tablets. Write with a pen, mark up PDFs, and type in English or Arabic (right to left included). Free and open source, under 4 MB.

- **Private by design.** The app has no network permission, so it cannot send your notes anywhere. There are no accounts and no tracking. Backups are files you choose where to keep, optionally encrypted with a password (AES-256-GCM).
- **Fast and small.** Plain Android views and the AndroidX Ink library; no web view, no ads.
- **Built for pen and finger together.** Palm rejection, pen double tap on supported tablets, and one consistent set of gestures (see `GESTURES.md`).

## Download

Signed APKs are on the [Releases](../../releases) page, each with its SHA-256. Needs a 64-bit ARM Android tablet or phone, Android 10 or later. The signing certificate's SHA-256 is:

`5E:E9:D4:EA:DB:34:19:79:CD:C7:A7:EE:B2:B6:CA:EA:35:41:98:12:70:F2:18:3E:DE:F4:FB:BF:59:D7:96:A5`

Check it with `apksigner verify --print-certs Penable.apk`.

## Build

Needs JDK 21 and the Android SDK (API 36).

```
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

A build without the maintainer's key is signed with the debug key and cannot update an official install.

## Contributing and security

Issues and pull requests are welcome. Read `GESTURES.md` and `SETTINGS.md` before changing behaviour. To report a vulnerability, see `SECURITY.md`.

## Licence

Mozilla Public License 2.0 (`LICENSE`). Bundled fonts (Nunito Sans, IBM Plex Sans Arabic, Noto Naskh Arabic) are under the SIL Open Font License; the licences are in `app/src/main/assets/fonts`.
