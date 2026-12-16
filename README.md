# Cody Editor

A small VS Code-style code editor for Android. Phase 1 provides the Rust text
engine, the Compose editor, and an APK workflow. Phase 2 adds tree-sitter
syntax highlighting for Python, Rust, JavaScript, JSON, HTML, and Markdown.

## Project layout

```text
.
├── core/                         Rust text editor engine (no Android code)
│   ├── Cargo.toml
│   ├── Cargo.lock
│   └── src/
│       ├── lib.rs                EditorBuffer, highlighting, tests
│       └── bin/uniffi-bindgen.rs UniFFI binding generator entry point
├── app/                          Android app module
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/dev/cody/editor/
│       │   │   ├── MainActivity.kt
│       │   │   ├── EditorScreen.kt
│       │   │   ├── EditorViewModel.kt
│       │   │   ├── SyntaxHighlighting.kt
│       │   │   ├── TextEdit.kt
│       │   │   └── ui/theme/Theme.kt
│       │   └── res/
│       └── test/java/dev/cody/editor/
│           ├── TextEditTest.kt
│           └── SyntaxHighlightingTest.kt
├── gradle/                       Version catalog + Gradle wrapper
├── .github/workflows/build.yml   CI: Rust + UniFFI + Android APK
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
└── README.md
```

These paths are generated and ignored by git:

- `app/src/main/java/uniffi/` — Kotlin bindings generated from the Rust library.
- `app/src/main/jniLibs/` — Android `.so` libraries built by `cargo-ndk`.
- `core/target/`, `.gradle/`, `.kotlin/`, `build/`, `app/build/`.

## Architecture

- **Rust core (`core/`)**: `EditorBuffer` wraps a `ropey::Rope` and exposes
  editing, undo/redo, line access, path open/save, language detection, and
  syntax highlighting through UniFFI proc-macro exports. Edit indices are
  Unicode scalar (`char`) indices. Text is stored as UTF-8.
- **Incremental tree-sitter parsing**: each buffer keeps a tree-sitter
  `Parser`, the previous `Tree`, and a compiled highlight `Query`. Every
  insert, delete, undo, and redo computes a tree-sitter `InputEdit`, calls
  `Tree::edit`, and re-parses the new text against the edited old tree. The
  language and query are selected once per file open or save-as.
- **Language detection**: `setLanguageFromPath` recognizes `.py`, `.rs`,
  `.js`/`.mjs`/`.cjs`/`.jsx`, `.json`, `.html`/`.htm`, and
  `.md`/`.markdown`/`.mdown`/`.mkd`, case-insensitively. Every other file
  extension falls back to `Plain Text` with no spans.
- **Highlight API**: `highlights(startLine, endLine)` returns half-open
  `HighlightSpan` records with absolute UTF-16 code-unit offsets and a
  `TokenKind` (`KEYWORD`, `STRING`, `COMMENT`, `NUMBER`, `FUNCTION`, `TYPE`,
  `OPERATOR`, `PUNCTUATION`, `PLAIN`). UTF-8 tree-sitter byte positions are
  converted to UTF-16 through a cached line-start index, so emoji and other
  non-ASCII text line up exactly with Kotlin strings.
- **Capture mapping**: the bundled official grammar highlight queries are
  mapped to the small token enum. More specific captures (for example
  `string.special.key`, `tag`, `text.title`, `function`, `type`) are folded
  into the same category set. Overlapping captures of the same kind are
  merged before being sent to Kotlin.
- **Compose app (`app/`)**: `EditorViewModel` owns the single Rust
  `EditorBuffer`. Every text field change is reduced to one minimal
  replacement (`TextEdit.kt`) and applied through `buffer.delete` /
  `buffer.insert`; Kotlin never treats its string as the source of truth.
  `SyntaxHighlightTransformation` applies `SpanStyle` colors through a
  `VisualTransformation` without changing the text or offset mapping.
- **Bounded highlighting work**: the legacy `BasicTextField` +
  `VisualTransformation` API does not expose its scroll offset, so the app
  requests spans for a bounded window around the cursor (150 lines either
  side). That window comfortably covers a phone viewport while keeping large
  files responsive; `onTextLayout` supplies the cursor line without scanning
  the document on every keystroke.
- **Dark theme**: the Compose color scheme and Android window theme are dark.
  Syntax colors are a VS Code-like palette with a distinct color per
  `TokenKind`.
- **File access**: Open and Save use Android's Storage Access Framework
  (`OpenDocument` / `CreateDocument`) with no storage permissions. Content
  streams are read/written as UTF-8 through `ContentResolver`; the Rust
  path-based `open`/`save` methods are also implemented and tested.
- **Threading**: file reads/writes and the initial grammar parse for an opened
  document run on `Dispatchers.IO`. Compose state and buffer edits stay on the
  main thread.

## Pinned versions

Chosen from stable releases as of 2026-12-16:

| Component | Version |
| --- | --- |
| `ropey` | `=1.6.1` |
| `tree-sitter` | `=0.27.3` |
| `tree-sitter-python` | `=0.25.0` |
| `tree-sitter-rust` | `=0.24.2` |
| `tree-sitter-javascript` | `=0.25.0` |
| `tree-sitter-json` | `=0.24.8` |
| `tree-sitter-html` | `=0.23.2` |
| `tree-sitter-md` | `=0.5.4` |
| `uniffi` | `=0.33.0` |
| `cargo-ndk` | `4.1.2` |
| Android Gradle Plugin | `9.5.3` |
| Gradle | `9.9.4` (wrapper) |
| Kotlin / Compose compiler plugin | `2.5.0` |
| Compose BOM | `2026.12.00` |
| `androidx.activity:activity-compose` | `1.13.0` |
| `androidx.lifecycle` | `2.11.1` |
| JNA | `5.19.1` |
| `compileSdk` / minor API | `37` / `37.2` |
| `targetSdk` | `36` |
| `minSdk` | `26` |

AGP 9.5 has built-in Kotlin support, so the project does not apply the old
`org.jetbrains.kotlin.android` plugin. Only
`org.jetbrains.kotlin.plugin.compose` is applied alongside
`com.android.application`.

## Local checks in Termux

Run the Rust core tests and checks. The grammar crates compile bundled C code,
so Termux needs its normal `clang`/`cc` toolchain (the Rust package setup
usually provides it):

```bash
cd ~/cody/core && cargo test --locked
cd ~/cody/core && cargo check --locked --all-targets
```

Generate Kotlin bindings and compile the app on a machine with an Android SDK
and JDK 17+ (the CI workflow does this automatically):

```bash
cd ~/cody/core && cargo build --locked --lib
cd ~/cody/core && cargo run --locked --features cli --bin uniffi-bindgen -- generate --library target/debug/libcody_core.so --language kotlin --out-dir ../app/src/main/java
cd ~/cody && ./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
A complete APK needs the Rust `.so` files under `app/src/main/jniLibs/`; the
GitHub Actions workflow builds them for `arm64-v8a`, `armeabi-v7a`, and
`x86_64` using the Android NDK. `cargo-ndk` points the grammar crates' C build
at the NDK clang, so no separate C compiler setup is needed in CI.

## GitHub Actions build and APK download

Push the repository to GitHub. On every push to `main` (and manually via
**Run workflow**), the **Build Android APK** workflow:

1. Installs JDK 17, Android SDK platform 37.2, build tools 36.0.0, NDK
   28.2.13676358, and Rust Android targets.
2. Runs `cargo test --locked`, builds the host library, and generates the
   UniFFI Kotlin bindings.
3. Cross-compiles `libcody_core.so`, including the tree-sitter grammar C
   code, for all three Android ABIs with `cargo-ndk`.
4. Verifies that each ABI's `.so` exists, runs app unit tests, and builds the
   APK with `./gradlew assembleDebug`.
5. Verifies that the APK contains `libcody_core.so` for every ABI and uploads
   the APK as the artifact **cody-editor-debug-apk**.

To install the APK from a phone browser:

1. Open the repository on GitHub, tap **Actions**, and select the latest
   **Build Android APK** run.
2. Under **Artifacts**, tap **cody-editor-debug-apk** to download the zip.
3. Extract the zip with your file manager or Termux and open
   `app-debug.apk` to install it (allow "Install unknown apps" for the file
   manager or browser if Android asks).

From Termux, after downloading the artifact zip into `~/storage/downloads`:

```bash
cd ~/storage/downloads && unzip -o cody-editor-debug-apk.zip -d cody-apk
termux-open ~/storage/downloads/cody-apk/app-debug.apk
```

## Scope

Implemented through Phase 2: buffer editing, undo/redo, line count/line
access, Rust path open/save, SAF Open/Save, tree-sitter syntax highlighting
for six languages, incremental re-parsing, UTF-16 span conversion, dark syntax
colors, language label, tests, and the APK workflow.

Not yet included: file explorer/tabs, search, Git, LSP, and terminal.
