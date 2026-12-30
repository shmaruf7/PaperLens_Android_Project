# PaperLens

[![Build APK](https://github.com/shmaruf7/PaperLens_Android_Project/actions/workflows/build-apk.yml/badge.svg)](https://github.com/shmaruf7/PaperLens_Android_Project/actions/workflows/build-apk.yml)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)

A free, ad-free document scanner for Android. It scans and cleans up pages, reads **Bangla and English** text, opens and edits documents, and answers questions about them with an optional AI assistant.

**[Download the APK](https://github.com/shmaruf7/PaperLens_Android_Project/releases)** · [Features](#features) · [Install](#install) · [Build from source](#build-from-source)

| Home | List view, dark | PDF reader | Scanned document |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/home.png" width="200" alt="Home screen with eight tools and a grid of recent files"> | <img src="docs/screenshots/home-dark.png" width="200" alt="Home screen in the dark theme with a list of recent files"> | <img src="docs/screenshots/pdf-reader.png" width="200" alt="A PDF open in the reader, with buttons to edit it or turn it into Word"> | <img src="docs/screenshots/scan.png" width="200" alt="A scanned document with its editing tools"> |

*All documents in the pictures are made-up samples.*

## Features

### Scan
- **Smart Camera** crops a photo to the page border and saves it straight to the Gallery.
- **Document** finds the edges, takes the picture and straightens it.
- **Book** goes on page after page, by hand or automatically, and can split an open book into two pages.
- **ID card** takes the front and the back, finds the card even when it is tilted, and puts both sides on one A4 page.
- **Auto enhance** removes shadows, creases, stains and small reflections and keeps the text sharp.
- **Flatten** levels the lines of a folded or curled page.

<p align="center">
  <img src="docs/screenshots/auto-enhance.jpg" width="640" alt="A page with a dark shadow, and the same page after Auto enhance"><br>
  <em>Auto enhance: before and after</em>
</p>
<p align="center">
  <img src="docs/screenshots/id-card-and-flatten.png" width="640" alt="The edges of an ID card found automatically, and a curled page before and after Flatten"><br>
  <em>ID card edges, and a curled page before and after Flatten</em>
</p>

### Edit and organise
- Crop with four corners or curved sides, rotate, filters, brightness and contrast.
- Pen, highlighter, text, handwritten signature, and a cleanup brush for marks and stains.
- Reorder, duplicate, split, add and delete pages; combine scans.
- Recent files as a list or a grid, with search in names *and* in the text inside scans.

### Text recognition
- Bangla and English, on the phone, without a page limit.
- Copy, correct and share the text, or make a clean typed page from it.
- Tap phone numbers, e-mail addresses and links that were found.

### Documents and PDF
- Reads PDF, Word, PowerPoint, Excel, OpenDocument, RTF, EPUB, CSV, Markdown, web pages and text files.
- **Edit PDF:** change or remove a line of text, add text, drawings, pictures and signatures, and move, turn, add or delete pages.
- **PDF to Word** keeps paragraphs, ruled tables and pictures.
- Exports scans as PDF (searchable, compressed, or protected with a password), Word, text or JPEG.

### AI assistant (optional)
- Ask about a document by text or voice, in English or Bangla. Answers cite the page numbers.
- One tap for a summary, key points, dates and amounts, a simple explanation or a translation.
- **Read with AI** for handwriting and damaged pages. It asks first and marks what it can't read.

### Google Drive backup (optional, in testing)
- Sign in with Google to keep scans, opened files and settings in your own Drive, and get them back after a reinstall or on a new phone.
- For now, only Google accounts that were added as testers can sign in.

Everything except the AI assistant and the backup works offline, once the scanner module has been downloaded at the first scan.

## Install

You need Android 8.0 or newer with Google Play services, and about 1.7 GB of RAM or more for the document scanner.

1. Open [Releases](https://github.com/shmaruf7/PaperLens_Android_Project/releases) on your phone and download the APK of the newest version.
2. Open the file, and allow your browser or file manager to install apps if Android asks.
3. Keep the internet on for the first scan, because the scanner module is downloaded then.

To update, install the new APK over the old one. Your files and settings stay.

### Turn on the AI assistant
1. Create a free key in [Google AI Studio](https://aistudio.google.com/app/apikey).
2. In PaperLens, open **Settings**, paste it under **Gemini API key** and tap **Save & test**.

The free tier has limits per minute and per day.

## Privacy

- PaperLens has no ads and no server of its own, and it works without an account.
- Page text, and page images if you allow them, go to Google's Gemini only when you use the AI features.
- The Gemini key is stored on the phone, and in your Drive backup if you turn that on.
- The backup is in a hidden folder of your own Google Drive. PaperLens can't see your other Drive files. The files are not encrypted with a password of your own.
- Deleting a file in the app also removes it from the backup. **Settings > Delete the backup** removes all of it.

## Build from source

**Android Studio:** clone the repository, choose **File > Open**, select the `PaperLens` folder, wait for the Gradle sync, then use **Build > Build APK(s)** (or **Build > Generate App Bundles or APKs > Generate APKs**).

**Command line**, with JDK 17 or 21 and the Android SDK:

```sh
./gradlew testDebugUnitTest assembleDebug
```

On Windows PowerShell:

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions also builds one after every push.

An APK that you build is signed with your own key. It can't be installed over the released one, and Google sign-in needs the setup below.

<details>
<summary><b>Google Cloud setup for the Drive backup</b></summary>

1. Create a project in [Google Cloud](https://console.cloud.google.com/projectcreate) and enable the *Google Drive API*.
2. Fill in *Google Auth Platform* with the audience *External*.
3. Under *Clients*, create an *Android* client with the package name `com.paperlens.scanner` and the SHA-1 of the key that signs your APK.
4. While the app is in *Testing*, only the accounts under *Audience > Test users* can sign in, and Google ends their login after 7 days. *Publish app* removes both limits.

</details>

## Project structure

```
app/src/main/java/com/paperlens/scanner/
  data/      models, document storage, settings
  imaging/   Auto enhance, edge finding, flattening, filters, ID card layout
  ocr/       text recognition: ML Kit (English), Tesseract (Bangla and English)
  reader/    document reader for Office, e-book and text formats, library of opened files
  pdf/       PDF export, viewer and editor, PDF to Word, Word export
  backup/    Google sign-in, Drive client, backup and restore
  ai/        Gemini client and prompts
  ui/        Jetpack Compose screens
app/src/main/assets/   Tesseract models and Noto fonts
```

## Known limits

- Flatten follows lines of writing or tables, so it can't help a page without any.
- Text that is completely hidden by a reflection can't be recovered. PaperLens warns about strong reflections so that you can scan again.
- Charts, SmartArt and animations are not shown in Office files, and older formats (.doc, .ppt, .rtf) lose some formatting. Office files with a password can't be opened.
- PDF to Word doesn't rebuild columns or tables without lines. Check the text of Bangla and scanned pages.
- Changing text in a PDF covers the old line. The covered text stays inside the file unless you choose *Remove it completely*, which turns that page into a picture.
- The quality of Bangla text recognition depends on the print. For handwriting, Read with AI usually works better.

## Credits

Google ML Kit · [Tesseract4Android](https://github.com/adaptech-cz/Tesseract4Android) and tessdata_fast (Apache-2.0) · [PdfBox-Android](https://github.com/TomRoush/PdfBox-Android) (Apache-2.0) · Noto Sans (SIL OFL 1.1) · Jetpack Compose
