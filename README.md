# Cody Editor

A small VS Code-style code editor for Android. Phase 1 built the Rust text
engine, the Compose editor, and the APK workflow. Phase 2 added tree-sitter
syntax highlighting. Phase 3 adds multiple file tabs, a Storage Access
Framework file explorer, session restore, and signed release builds.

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
│   ├── build.gradle.kts          Debug/release signing configuration
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/dev/cody/editor/
│       │   │   ├── MainActivity.kt
│       │   │   ├── EditorScreen.kt          Tabs, drawer, dialogs, editor
│       │   │   ├── EditorViewModel.kt       Tabs, buffers, explorer, session
│       │   │   ├── TabList.kt               Pure per-tab state logic
│       │   │   ├── Explorer.kt              Explorer node/row models
│       │   │   ├── DocumentIo.kt            SAF UTF-8 read/write + limits
│       │   │   ├── SessionStore.kt          Folder/tab session persistence
│       │   │   ├── SyntaxHighlighting.kt    Compose span colors
│       │   │   ├── TextEdit.kt
│       │   │   └── ui/theme/Theme.kt
│       │   └── res/
│       │       ├── drawable/                Menu, folder, and file icons
│       │       └── values*/themes.xml
│       └── test/java/dev/cody/editor/
│           ├── TextEditTest.kt
│           ├── TabListTest.kt
│           └── SyntaxHighlightingTest.kt
├── gradle/                       Version catalog + Gradle wrapper
├── .github/workflows/build.yml   CI: Rust + UniFFI + debug/release APKs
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

### Rust core

`EditorBuffer` wraps a `ropey::Rope` and exposes editing, undo/redo, line
access, path open/save, language detection, and syntax highlighting through
UniFFI. Each open tab in the app owns a separate `EditorBuffer`, so text,
undo history, tree-sitter trees, and highlight queries are all independent.

Text is stored as UTF-8 and edit indices are Unicode scalar (`char`) indices.
Highlight spans use absolute UTF-16 code-unit offsets, which line up exactly
with Kotlin strings and Compose text.

### Tabs

- `TabList` is an immutable, tested state machine. Tabs are identified by
  document URI, so opening a file that is already open switches to its tab.
- Each tab keeps its display name, dirty flag, cursor offset, vertical scroll
  state, horizontal scroll state, and Rust buffer.
- The tab bar at the top switches tabs, closes with `×`, and shows a dot on
  dirty tabs. Closing a dirty tab opens a Save / Discard / Cancel dialog.
- Switching tabs restores that tab's text, cursor, and scroll position.
- Undo and redo operate on the active tab only.

### File explorer

- The left drawer opens by swiping from the left edge or tapping the menu icon.
- **Open Folder** uses `ACTION_OPEN_DOCUMENT_TREE`
  (`ActivityResultContracts.OpenDocumentTree`) and calls
  `takePersistableUriPermission`, so the same folder is available after an app
  restart.
- Folders are listed lazily: a directory's children are queried only when it is
  expanded. Rows are sorted folders first, then files, case-insensitively; each
  row shows a folder or file icon.
- Tapping a file opens it in a tab. Tapping a folder expands or collapses it.
- Long-pressing a folder offers New File, New Folder, Rename, and Delete.
  Long-pressing a file offers Rename and Delete. Delete asks for confirmation.
- New files are created through `DocumentFile` and opened immediately.

### Safety and persistence

- Files larger than 2 MB show an "Open anyway / Cancel" warning before reading.
- Binary files are refused with a clear message. Detection rejects files with
  NUL bytes in the first 8 KB and files that are not valid UTF-8.
- Reads are hard-capped at 20 MB to protect phone memory.
- A missing or renamed document produces a clear error dialog instead of a
  crash. Save failures caused by files moved or deleted outside the app are
  handled the same way.
- `EditorViewModel` owns tabs, buffers, explorer state, and scroll positions, so
  they survive screen rotation.
- `SessionStore` persists the open folder URI, ordered tab URIs, active tab, and
  per-tab cursor in SharedPreferences. On startup the app restores the folder
  and reopens those files. Unsaved in-memory edits are not persisted; files
  are restored from disk.

### Syntax highlighting

The Rust engine keeps a tree-sitter parser, previous tree, and compiled
highlight query per buffer. Every insert, delete, undo, and redo computes an
`InputEdit`, calls `Tree::edit`, and re-parses the new text against the old
tree. The app requests spans only for the visible line range plus a 30-line
margin, so scrolling large files stays responsive.

Languages: Python, Rust, JavaScript, JSON, HTML, and Markdown. Unknown
extensions fall back to plain text. A `VisualTransformation` applies the dark
VS Code-like palette without changing text or offset mapping, and the status
bar shows the active language.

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
| `androidx.documentfile:documentfile` | `1.1.0` |
| JNA | `5.19.1` |
| `compileSdk` / minor API | `37` / `37.2` |
| `targetSdk` | `36` |
| `minSdk` | `26` |

AGP 9.5 has built-in Kotlin support, so only
`org.jetbrains.kotlin.plugin.compose` is applied alongside
`com.android.application`.

## Local checks in Termux

```bash
cd ~/cody/core && cargo test --locked
cd ~/cody/core && cargo check --locked --all-targets
```

Generate Kotlin bindings and run app unit tests/build locally when an Android
SDK and JDK 17+ are available:

```bash
cd ~/cody/core && cargo build --locked --lib
cd ~/cody/core && cargo run --locked --features cli --bin uniffi-bindgen -- generate --library target/debug/libcody_core.so --language kotlin --out-dir ../app/src/main/java
cd ~/cody && ./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon
cd ~/cody && ./gradlew :app:assembleRelease --no-daemon
```

A complete APK needs the Rust `.so` files under `app/src/main/jniLibs/`; the
GitHub Actions workflow builds them for `arm64-v8a`, `armeabi-v7a`, and
`x86_64` with the Android NDK.

## Release signing

Release signing reads four environment variables, which CI fills from GitHub
Actions secrets:

- `KEYSTORE_BASE64` — base64 encoding of the `.jks` keystore.
- `KEYSTORE_PASSWORD` — keystore password.
- `KEY_ALIAS` — key alias.
- `KEY_PASSWORD` — key password.

The workflow decodes `KEYSTORE_BASE64` into a temporary file under
`$RUNNER_TEMP`, exports `KEYSTORE_FILE` plus the password/alias variables to
Gradle, runs `./gradlew :app:assembleRelease`, verifies the result with
`apksigner verify`, and deletes the temporary keystore with an `always()` step.
Secret values are never written into the repository.

If the four variables are absent (for example a local Termux build or a pull
request from a fork), `app/build.gradle.kts` falls back to the debug signing
key so `assembleRelease` still produces an installable APK. Minification and
resource shrinking are disabled for now.

`*.jks`, `*.keystore`, and `*.b64` are ignored by git.

## GitHub Actions build and APK download

On every push to `main` (and manually via **Run workflow**), the
**Build Android APK** workflow:

1. Installs JDK 17, Android SDK platform 37.2, build tools 36.0.0, NDK
   28.2.13676358, and the Rust Android targets.
2. Runs `cargo test --locked`, builds the host library, and generates UniFFI
   Kotlin bindings.
3. Cross-compiles `libcody_core.so` for all three ABIs with `cargo-ndk`.
4. Runs app unit tests and builds `app-debug.apk`.
5. Builds `app-release.apk` with release signing when the secrets are present.
6. Verifies both APKs contain the Rust libraries, verifies the release
   signature, and cleans up the temporary keystore.

Artifacts:

- **cody-editor-debug-apk** — `app/build/outputs/apk/debug/app-debug.apk`.
- **cody-editor-release-apk** — `app/build/outputs/apk/release/app-release.apk`.

To install from a phone browser:

1. Open the repository on GitHub, tap **Actions**, and select the newest
   **Build Android APK** run.
2. Under **Artifacts**, download **cody-editor-release-apk** (or the debug
   artifact).
3. Extract the zip with your file manager or Termux and open the `.apk` to
   install it. Allow "Install unknown apps" if Android asks.

From Termux, after downloading an artifact zip into `~/storage/downloads`:

```bash
cd ~/storage/downloads && unzip -o cody-editor-release-apk.zip -d cody-apk
termux-open ~/storage/downloads/cody-apk/app-release.apk
```

## Scope

Implemented through Phase 3: multiple independent tabs, per-tab undo history,
cursor and scroll restore, file explorer with lazy folder loading and file
operations, persisted folder access, session restore, large/binary file
protection, dark syntax highlighting, release signing, tests, and CI APK
artifacts.

Not yet included: search, Git, LSP, and terminal.
