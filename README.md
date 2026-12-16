# Cody Editor

A small VS Code-style code editor for Android. Phase 1 provides a Rust text
engine, a Jetpack Compose screen, and a GitHub Actions build that produces a
downloadable debug APK.

## Project layout

```text
.
├── core/                         Rust text editor engine (no Android code)
│   ├── Cargo.toml
│   ├── Cargo.lock
│   └── src/
│       ├── lib.rs                EditorBuffer API + unit tests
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
│       │   │   ├── TextEdit.kt
│       │   │   └── ui/theme/Theme.kt
│       │   └── res/
│       └── test/java/dev/cody/editor/TextEditTest.kt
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
  `new`, `fromText`, `open`, `insert`, `delete`, `text`, `lineCount`, `line`,
  `undo`, `redo`, `canUndo`, `canRedo`, and `save` through UniFFI proc-macro
  exports. All indices are Unicode scalar (`char`) indices. Text is stored as
  UTF-8, and line content returned by `line` excludes the trailing LF/CRLF.
  Every edit records an undo entry and clears the redo stack.
- **Generated bindings**: UniFFI 0.33 generates Kotlin in package
  `uniffi.cody_core` under `app/src/main/java/uniffi/cody_core/`. Errors are
  exposed as `EditorException` (`Io`, `OutOfBounds`, `InvalidRange`,
  `Poisoned`).
- **Compose app (`app/`)**: `EditorViewModel` owns the single Rust
  `EditorBuffer`. The text field's value is mirrored into Compose state, and
  every text change is reduced to one minimal replacement (`TextEdit.kt`),
  converted from UTF-16 offsets to Unicode scalar indices, and applied with
  `buffer.delete` / `buffer.insert`. Undo, Redo, line count, and the current
  text all come from Rust; Kotlin never stores an editable copy as the source
  of truth.
- **File access**: Open and Save use Android's Storage Access Framework
  (`OpenDocument` / `CreateDocument`) so no storage permissions are required.
  Because SAF content URIs are not filesystem paths on modern Android, the app
  reads/writes UTF-8 through `ContentResolver` streams and loads/saves the Rust
  buffer with `EditorBuffer.fromText` and `buffer.text()`. The Rust
  path-based `open`/`save` methods are implemented and covered by Rust tests.
- **Threading**: file reads/writes run on `Dispatchers.IO`; Compose state and
  Rust buffer calls stay on the main thread.

## Pinned versions

Chosen from stable releases as of 2026-12-16:

| Component | Version |
| --- | --- |
| `ropey` | `=1.6.1` |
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

Run the Rust core tests and checks (no Android tooling needed):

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
`x86_64` using the Android NDK.

## GitHub Actions build and APK download

Push the repository to GitHub. On every push to `main` (and manually via
**Run workflow**), the **Build Android APK** workflow:

1. Installs JDK 17, Android SDK platform 37.2, build tools 36.0.0, NDK
   28.2.13676358, and Rust Android targets.
2. Runs `cargo test --locked`, builds the host library, and generates the
   UniFFI Kotlin bindings.
3. Cross-compiles `libcody_core.so` for Android with `cargo-ndk`.
4. Runs app unit tests and `./gradlew assembleDebug`.
5. Uploads the APK as the artifact **cody-editor-debug-apk**.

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

## Phase 1 scope

Implemented: buffer editing, undo/redo, line count/line access, Rust path
open/save, SAF Open/Save in the app, unit tests, and the APK workflow.
Not yet included: syntax highlighting/tree-sitter, file explorer/tabs, search,
Git, LSP, and terminal.
