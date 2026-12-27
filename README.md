# Opensolr PDF Reader

A very simple PDF reader for Android. It opens a PDF and gets out of the way.

[Google Play](https://play.google.com/store/apps/details?id=com.opensolr.pdf) ·
[Download the APK](https://github.com/phpcip/opensolr-pdf-reader/releases/latest/download/opensolr-pdf-reader.apk) ·
[Documentation](https://opensolr.com/opensolr-pdf-reader-docs)

## What it does

- The pages fill the screen, one under the other. A tap shows the way back to the app the PDF came from, the page number, Print and Share; another tap hides them.
- Pinch or double tap to zoom, drag and fling to move.
- Long press a word to select it, keep the finger down or drag the two handles to select more, across pages, then Copy. **Whole page** selects every word on the page. On a scanned page the text is read on the phone, in English and Romanian.
- A PDF protected with a password asks for it and opens. The password is never saved. Share sends the file still protected; Print, and Save as PDF on Android's print screen, give the pages without the password.
- Share: Add to Dropbox first when the Dropbox app is on the phone, then the two apps you share PDFs to most, then all the others.
- Set it as the default PDF viewer: open any PDF, pick Opensolr PDF Reader and tap **Always**.

## Install

Android 8.0 or newer. The app is free and needs no account. Install it from [Google Play](https://play.google.com/store/apps/details?id=com.opensolr.pdf), or download [opensolr-pdf-reader.apk](https://github.com/phpcip/opensolr-pdf-reader/releases/latest/download/opensolr-pdf-reader.apk) on your phone and allow the install when Android asks.

## Your data

Your PDFs never leave the phone unless you share them. The Google Play build has no network permission at all. The GitHub build uses the network for one thing only: checking the latest GitHub release once a day and installing it when you tap Update.

## Build from source

```
./gradlew assembleGithubRelease bundlePlayRelease
```

JDK 17 or newer and the Android SDK platform 36 are needed. A `signing.properties` next to `build.gradle.kts` signs the release build (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Never commit it.

## Third-party

| Part | Licence |
|---|---|
| [PDFium](https://pdfium.googlesource.com/pdfium/) through [PdfiumAndroidKt](https://github.com/johngray1965/PdfiumAndroidKt) | BSD 3-Clause / Apache 2.0 |
| [Tesseract](https://github.com/tesseract-ocr/tesseract) through [Tesseract4Android](https://github.com/adaptech-cz/Tesseract4Android) | Apache 2.0 |
| [tessdata_fast](https://github.com/tesseract-ocr/tessdata_fast) `eng`, `ron` | Apache 2.0 |
| [Space Grotesk](https://github.com/floriankarsten/space-grotesk) | SIL Open Font License 1.1 |

## Licence

MIT, see [LICENSE](LICENSE).
