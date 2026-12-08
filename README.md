# DocRe

Ask questions about your own documents on an Android phone, fully offline. A small language model
(Qwen3.5, Apache-2.0) runs on the phone through [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT).

## What v0.1 does

- Add up to 20 documents: `.docx`, `.xlsx`, `.csv`, `.txt`, text-based `.pdf` (English).
- Each document is prepared once ("Preparing…" then "Ready"): text is split into passages and
  spreadsheet sheets become typed SQL tables.
- Each answer comes as a card with a label: **From the document**, **Inferred**, **Partly** or
  **Not in the document**, plus verbatim quotes and their location.
- Maths on spreadsheets is done by SQLite, never by the model. The model only writes a read-only
  query; the card shows the query and any assumption ("How it was worked out").
- Several documents answer separately, one card each. Documents are never compared or merged.
- The model is downloaded once from Hugging Face. After that nothing goes online.

## How an answer is built

1. Search all passages with BM25 (keyword search) and pick the documents that match.
2. Spreadsheet documents: the model writes one `SELECT` for the question (constrained to JSON by a
   grammar). It is checked to be read-only and run on a read-only connection to that document's
   own database file. If it fails twice, the text path is used instead.
3. Text documents: the model reads the top 5 passages and returns `{status, answer, sources}`.
4. Verifier: quotes are picked by code from the cited passages (so they are always verbatim);
   an answer whose words are not backed by the passages is withheld; numbers that are not in the
   passages turn the label to **Partly** and are listed.

## Layout

- `engine/` plain Kotlin, no Android code: parsers, search, table store, answerers, verifier.
  Unit tests run on any computer: `./gradlew :engine:test`.
- `app/` Android app: one screen, llama.cpp JNI bridge (`app/src/main/cpp`), PDF via PdfBox-Android.
- `third_party/llama.cpp` git submodule, pinned to release v1.1.1.

## Build

GitHub Actions builds the APK on every push to `main` and publishes it as the **dev** release.
Locally: Android Studio, or `git submodule update --init` then `./gradlew :app:assembleRelease`
(needs the Android SDK and NDK 29).

## Testing on a phone

1. Install `DocRe.apk` from the **dev** release (allow installing from your browser if asked).
2. Step 1: pick **Small (0.8B)** and tap **Download model** on Wi-Fi.
3. Step 2: add a document and wait for **Ready**.
4. Step 3: ask questions. Tap **Share log** to send all questions and answers for scoring.

## Licences

Everything used is commercially safe: llama.cpp MIT, Qwen3.5 Apache-2.0, PdfBox-Android
Apache-2.0, AndroidX/Material Apache-2.0, kotlinx Apache-2.0.
