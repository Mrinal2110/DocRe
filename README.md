# DocRe

Ask questions about your own files on an Android phone. Answers are always the file's own sentences,
with document, page and paragraph, or exactly "Not Provided in Docs". Nothing is ever written in
DocRe's own words. Short files are answered fully offline; long ones (over 20 pages) will be answered
by a one-time online reading (not built yet).

## Code map

Each part of the answer pipeline lives in one file, so "show me the code for X" has one answer.

| Part | What it does | File |
|---|---|---|
| 1 Reader | Opens a file, gives paragraphs with page / section / paragraph numbers | `engine/.../Parsers.kt` |
| 2 Indexer | Cuts paragraphs into ~120-word passages that remember where each paragraph starts | `engine/.../Chunker.kt`, `Types.kt` (`Ref`, `Chunk`) |
| 3 Question understanding | Small talk, follow-ups ("his dream" after "Who is Zoro?") | `engine/.../Chat.kt` (`SmallTalk`), `Library.kt` (`resolvePronouns`) |
| 4 Search | Keyword search (BM25) with spelling variants for names | `engine/.../Search.kt` |
| 5 Answer finder | The 110 MB model that marks the answer words in a passage | `engine/.../AnswerFinder.kt` |
| 6 Checker | Keeps a pick or drops it; "Direct match" or "Related match" | `engine/.../Checker.kt` |
| 7 Presenter | Up to 3 passages, references, "look here" pointers, "Not Provided in Docs" | `engine/.../Presenter.kt` |
| 8 Chat screen | Chat bubbles, highlighted answer words, tap a reference to see the paragraph | `app/.../ui/ChatScreen.kt` |
| Files screen | Add / remove files, reading status, one-time answer-finder download | `app/.../ui/FilesScreen.kt` |
| Library | Stores files and passages (SQLite), runs parts 1–4, hands off to 5–7 | `engine/.../Library.kt` |
| App wiring | Library + model + background reading + chat log | `app/.../Engine.kt`, `MainActivity.kt` |
| Phone specifics | SQLite, PDF text, ONNX Runtime, model download | `app/.../platform/` |

`engine/` is plain Kotlin with no Android code; its tests run anywhere: `./gradlew :engine:test`.
`eval/` scores each part on the test questions:
`UNCASED=1 ./gradlew :eval:chatEval -PchatArgs="MODEL.onnx VOCAB.txt eval/data OUT_DIR"`
(model files: the repo's `models` release, `bert-uncased-squad2-*`).

## Rules the code keeps

- Never invent: every shown sentence is checked to be word for word in the file.
- Up to 3 passages, Direct matches first; answers from different files side by side, never merged.
- Nothing fits: exactly "Not Provided in Docs", with a "look here" pointer when a paragraph holds most of the question's words.
- Files still being read: "Still reading …". Long files: handed to the online reading.
- One setting for "long": `Library.BOOK_PAGES` (20).

## Build and test on a phone

GitHub Actions builds the APK on every push and pull request. Pull requests publish it as the
**pr-test** release, `main` as **dev**. Install the APK, open **Files**, tap **Download** once
(110 MB), add files with **+**, then ask in **Chat**.

## Licences

All commercially safe: bert-base-uncased-squad2 (deepset) CC-BY-4.0, ONNX Runtime MIT,
PdfBox-Android Apache-2.0, AndroidX / Material Apache-2.0, kotlinx Apache-2.0, Material icons Apache-2.0.
