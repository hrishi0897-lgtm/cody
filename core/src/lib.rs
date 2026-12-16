//! Cross-platform text-editor engine for Cody Editor.
//!
//! The crate contains no Android-specific code. It exposes a small object API
//! through UniFFI's proc-macro scaffolding, and can be tested on any platform
//! with `cargo test`.

use std::fmt;
use std::fs;
use std::sync::{Arc, Mutex, MutexGuard};

use ropey::Rope;

uniffi::setup_scaffolding!();

/// Errors returned by [`EditorBuffer`].
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum EditorError {
    /// An index or line number was past the end of the buffer.
    OutOfBounds { index: u64, len: u64 },
    /// A delete range had `start > end`.
    InvalidRange { start: u64, end: u64 },
    /// A file could not be read or written.
    Io { reason: String },
    /// The internal buffer lock was poisoned by an earlier panic.
    Poisoned,
}

impl fmt::Display for EditorError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::OutOfBounds { index, len } => {
                write!(f, "index {index} is out of bounds (length {len})")
            }
            Self::InvalidRange { start, end } => {
                write!(f, "invalid range: start {start} is greater than end {end}")
            }
            Self::Io { reason } => write!(f, "I/O error: {reason}"),
            Self::Poisoned => write!(f, "editor buffer is unavailable after an internal panic"),
        }
    }
}

impl std::error::Error for EditorError {}

/// One reversible edit. Every public edit is an insertion, a deletion, or both.
#[derive(Debug)]
struct Edit {
    /// Unicode scalar index where the edit starts.
    char_index: usize,
    /// Text that was removed by the edit.
    removed: String,
    /// Text that was inserted by the edit.
    inserted: String,
}

impl Edit {
    fn undo(&self, rope: &mut Rope) {
        if !self.inserted.is_empty() {
            let inserted_len = self.inserted.chars().count();
            rope.remove(self.char_index..self.char_index + inserted_len);
        }
        if !self.removed.is_empty() {
            rope.insert(self.char_index, &self.removed);
        }
    }

    fn redo(&self, rope: &mut Rope) {
        if !self.removed.is_empty() {
            let removed_len = self.removed.chars().count();
            rope.remove(self.char_index..self.char_index + removed_len);
        }
        if !self.inserted.is_empty() {
            rope.insert(self.char_index, &self.inserted);
        }
    }
}

/// Mutable buffer state guarded by [`EditorBuffer`]'s mutex.
#[derive(Debug)]
struct BufferState {
    rope: Rope,
    undo_stack: Vec<Edit>,
    redo_stack: Vec<Edit>,
}

impl BufferState {
    fn new(rope: Rope) -> Self {
        Self {
            rope,
            undo_stack: Vec::new(),
            redo_stack: Vec::new(),
        }
    }

    fn insert(&mut self, char_index: u64, text: String) -> Result<(), EditorError> {
        let len = self.rope.len_chars();
        let index = checked_index(char_index, len)?;
        if text.is_empty() {
            return Ok(());
        }

        self.rope.insert(index, &text);
        self.undo_stack.push(Edit {
            char_index: index,
            removed: String::new(),
            inserted: text,
        });
        self.redo_stack.clear();
        Ok(())
    }

    fn delete(&mut self, start: u64, end: u64) -> Result<(), EditorError> {
        let len = self.rope.len_chars();
        let len_u64 = len as u64;

        if start > end {
            return Err(EditorError::InvalidRange { start, end });
        }
        if end > len_u64 {
            return Err(EditorError::OutOfBounds {
                index: end,
                len: len_u64,
            });
        }
        if start == end {
            return Ok(());
        }

        let start_index = start as usize;
        let end_index = end as usize;
        let removed = self.rope.slice(start_index..end_index).to_string();
        self.rope.remove(start_index..end_index);
        self.undo_stack.push(Edit {
            char_index: start_index,
            removed,
            inserted: String::new(),
        });
        self.redo_stack.clear();
        Ok(())
    }

    fn undo(&mut self) -> bool {
        let Some(edit) = self.undo_stack.pop() else {
            return false;
        };
        edit.undo(&mut self.rope);
        self.redo_stack.push(edit);
        true
    }

    fn redo(&mut self) -> bool {
        let Some(edit) = self.redo_stack.pop() else {
            return false;
        };
        edit.redo(&mut self.rope);
        self.undo_stack.push(edit);
        true
    }

    fn line_count(&self) -> u64 {
        self.rope.len_lines() as u64
    }

    fn line(&self, line_index: u64) -> Result<String, EditorError> {
        let count = self.rope.len_lines();
        if line_index >= count as u64 {
            return Err(EditorError::OutOfBounds {
                index: line_index,
                len: count as u64,
            });
        }

        let mut line = self.rope.line(line_index as usize).to_string();
        // `ropey` keeps line terminators in each line. The editor API returns
        // line content only, stripping the common LF / CRLF terminator.
        if line.ends_with('\n') {
            line.pop();
            if line.ends_with('\r') {
                line.pop();
            }
        } else if line.ends_with('\r') {
            line.pop();
        }
        Ok(line)
    }
}

fn checked_index(char_index: u64, len: usize) -> Result<usize, EditorError> {
    let len_u64 = len as u64;
    if char_index > len_u64 {
        return Err(EditorError::OutOfBounds {
            index: char_index,
            len: len_u64,
        });
    }
    Ok(char_index as usize)
}

/// A UTF-8 text buffer with undo/redo history.
///
/// All indices are **Unicode scalar indices** (Rust `char` positions), not
/// UTF-8 byte offsets and not UTF-16 code units. The buffer is safe to share
/// between threads.
#[derive(Debug, uniffi::Object)]
pub struct EditorBuffer {
    state: Mutex<BufferState>,
}

#[uniffi::export]
impl EditorBuffer {
    /// Creates an empty buffer.
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(BufferState::new(Rope::new())),
        })
    }

    /// Creates a buffer loaded from an in-memory string.
    #[uniffi::constructor]
    pub fn from_text(text: String) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(BufferState::new(Rope::from_str(&text))),
        })
    }

    /// Opens a UTF-8 file from a filesystem path into a fresh buffer.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, EditorError> {
        let text = fs::read_to_string(&path).map_err(|error| EditorError::Io {
            reason: format!("failed to open '{path}': {error}"),
        })?;
        Ok(Self::from_text(text))
    }

    /// Inserts `text` at the Unicode scalar index `char_index`.
    pub fn insert(&self, char_index: u64, text: String) -> Result<(), EditorError> {
        self.lock()?.insert(char_index, text)
    }

    /// Deletes the half-open range `[start, end)` in Unicode scalar indices.
    pub fn delete(&self, start: u64, end: u64) -> Result<(), EditorError> {
        self.lock()?.delete(start, end)
    }

    /// Returns the complete buffer as a string.
    pub fn text(&self) -> Result<String, EditorError> {
        Ok(self.lock()?.rope.to_string())
    }

    /// Returns the number of lines. An empty buffer has one empty line.
    pub fn line_count(&self) -> Result<u64, EditorError> {
        Ok(self.lock()?.line_count())
    }

    /// Returns one line's content without its trailing LF or CRLF.
    pub fn line(&self, line_index: u64) -> Result<String, EditorError> {
        self.lock()?.line(line_index)
    }

    /// Undoes the most recent edit. Returns `true` if an edit was undone.
    pub fn undo(&self) -> Result<bool, EditorError> {
        Ok(self.lock()?.undo())
    }

    /// Redoes the most recently undone edit. Returns `true` if an edit was redone.
    pub fn redo(&self) -> Result<bool, EditorError> {
        Ok(self.lock()?.redo())
    }

    /// Returns `true` when there is an edit available to undo.
    pub fn can_undo(&self) -> Result<bool, EditorError> {
        Ok(!self.lock()?.undo_stack.is_empty())
    }

    /// Returns `true` when there is an undone edit available to redo.
    pub fn can_redo(&self) -> Result<bool, EditorError> {
        Ok(!self.lock()?.redo_stack.is_empty())
    }

    /// Writes the complete buffer to a filesystem path as UTF-8.
    pub fn save(&self, path: String) -> Result<(), EditorError> {
        let text = self.text()?;
        fs::write(&path, text.as_bytes()).map_err(|error| EditorError::Io {
            reason: format!("failed to save '{path}': {error}"),
        })
    }
}

impl EditorBuffer {
    fn lock(&self) -> Result<MutexGuard<'_, BufferState>, EditorError> {
        self.state.lock().map_err(|_| EditorError::Poisoned)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};

    static NEXT_TEMP_ID: AtomicU64 = AtomicU64::new(0);

    /// A uniquely named file in the OS temp directory, removed on drop.
    struct TempFile {
        path: PathBuf,
    }

    impl TempFile {
        fn new(label: &str) -> Self {
            let id = NEXT_TEMP_ID.fetch_add(1, Ordering::Relaxed);
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .expect("system clock should be after 1970")
                .as_nanos();
            let path = std::env::temp_dir().join(format!(
                "cody_core_{label}_{}_{}_{}.txt",
                std::process::id(),
                nanos,
                id
            ));
            Self { path }
        }

        fn as_string(&self) -> String {
            self.path.to_string_lossy().into_owned()
        }
    }

    impl Drop for TempFile {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.path);
        }
    }

    #[test]
    fn new_buffer_is_empty_with_one_empty_line() {
        let buffer = EditorBuffer::new();

        assert_eq!(buffer.text().unwrap(), "");
        assert_eq!(buffer.line_count().unwrap(), 1);
        assert_eq!(buffer.line(0).unwrap(), "");
        assert!(!buffer.can_undo().unwrap());
        assert!(!buffer.can_redo().unwrap());
        assert!(!buffer.undo().unwrap());
        assert!(!buffer.redo().unwrap());
    }

    #[test]
    fn from_text_loads_content_and_resets_history() {
        let buffer = EditorBuffer::from_text("first\nsecond".to_string());

        assert_eq!(buffer.text().unwrap(), "first\nsecond");
        assert_eq!(buffer.line_count().unwrap(), 2);
        assert_eq!(buffer.line(0).unwrap(), "first");
        assert_eq!(buffer.line(1).unwrap(), "second");
        assert!(!buffer.can_undo().unwrap());
        assert!(!buffer.can_redo().unwrap());
    }

    #[test]
    fn insert_at_start_middle_and_end() {
        let buffer = EditorBuffer::from_text("hello world".to_string());

        // "Say: hello world" -> insert "," before the space at index 10.
        buffer.insert(0, "Say: ".to_string()).unwrap();
        buffer.insert(10, ",".to_string()).unwrap();
        buffer.insert(17, "!".to_string()).unwrap();

        assert_eq!(buffer.text().unwrap(), "Say: hello, world!");
        assert!(buffer.can_undo().unwrap());
        assert!(!buffer.can_redo().unwrap());
    }

    #[test]
    fn insert_accepts_the_end_index_and_rejects_past_it() {
        let buffer = EditorBuffer::from_text("abc".to_string());

        buffer.insert(3, "d".to_string()).unwrap();
        assert_eq!(buffer.text().unwrap(), "abcd");

        let error = buffer.insert(5, "x".to_string()).unwrap_err();
        assert_eq!(error, EditorError::OutOfBounds { index: 5, len: 4 });
        assert_eq!(buffer.text().unwrap(), "abcd");
    }

    #[test]
    fn insert_uses_unicode_scalar_indices() {
        let buffer = EditorBuffer::from_text("a😀b".to_string());

        // "a" is index 0, "😀" is index 1, "b" is index 2.
        buffer.insert(2, "!".to_string()).unwrap();
        assert_eq!(buffer.text().unwrap(), "a😀!b");

        buffer.insert(4, "🚀".to_string()).unwrap();
        assert_eq!(buffer.text().unwrap(), "a😀!b🚀");
    }

    #[test]
    fn empty_insert_is_a_noop_and_preserves_redo() {
        let buffer = EditorBuffer::from_text("a".to_string());
        buffer.insert(1, "b".to_string()).unwrap();
        assert!(buffer.undo().unwrap());
        assert!(buffer.can_redo().unwrap());

        buffer.insert(0, String::new()).unwrap();

        assert_eq!(buffer.text().unwrap(), "a");
        assert!(buffer.can_redo().unwrap());
        assert!(!buffer.can_undo().unwrap());
        assert!(buffer.redo().unwrap());
        assert_eq!(buffer.text().unwrap(), "ab");
    }

    #[test]
    fn empty_insert_still_validates_the_index() {
        let buffer = EditorBuffer::from_text("a".to_string());

        let error = buffer.insert(2, String::new()).unwrap_err();
        assert_eq!(error, EditorError::OutOfBounds { index: 2, len: 1 });
    }

    #[test]
    fn delete_removes_a_range_and_joins_lines() {
        let buffer = EditorBuffer::from_text("hello\nworld".to_string());

        // Delete "lo\nwo" (scalar indices 3..8).
        buffer.delete(3, 8).unwrap();

        assert_eq!(buffer.text().unwrap(), "helrld");
        assert_eq!(buffer.line_count().unwrap(), 1);
    }

    #[test]
    fn delete_validates_range_and_bounds() {
        let buffer = EditorBuffer::from_text("abc".to_string());

        assert_eq!(
            buffer.delete(2, 1).unwrap_err(),
            EditorError::InvalidRange { start: 2, end: 1 }
        );
        assert_eq!(
            buffer.delete(1, 4).unwrap_err(),
            EditorError::OutOfBounds { index: 4, len: 3 }
        );
        assert_eq!(
            buffer.delete(4, 4).unwrap_err(),
            EditorError::OutOfBounds { index: 4, len: 3 }
        );
        assert_eq!(buffer.text().unwrap(), "abc");
        assert!(!buffer.can_undo().unwrap());
    }

    #[test]
    fn empty_delete_is_a_noop_and_preserves_redo() {
        let buffer = EditorBuffer::from_text("a".to_string());
        buffer.insert(1, "b".to_string()).unwrap();
        assert!(buffer.undo().unwrap());

        buffer.delete(0, 0).unwrap();
        buffer.delete(1, 1).unwrap();

        assert_eq!(buffer.text().unwrap(), "a");
        assert!(buffer.can_redo().unwrap());
        assert!(!buffer.can_undo().unwrap());
        assert!(buffer.redo().unwrap());
        assert_eq!(buffer.text().unwrap(), "ab");
    }

    #[test]
    fn delete_handles_unicode_scalar_indices() {
        let buffer = EditorBuffer::from_text("a😀b🚀c".to_string());

        // Remove "😀b" (indices 1..3).
        buffer.delete(1, 3).unwrap();

        assert_eq!(buffer.text().unwrap(), "a🚀c");
    }

    #[test]
    fn line_count_and_line_content_cover_lf_crlf_and_trailing_newline() {
        let buffer = EditorBuffer::from_text("alpha\r\n\r\nbeta\ngamma\n".to_string());

        assert_eq!(buffer.line_count().unwrap(), 5);
        assert_eq!(buffer.line(0).unwrap(), "alpha");
        assert_eq!(buffer.line(1).unwrap(), "");
        assert_eq!(buffer.line(2).unwrap(), "beta");
        assert_eq!(buffer.line(3).unwrap(), "gamma");
        assert_eq!(buffer.line(4).unwrap(), "");
    }

    #[test]
    fn line_lookup_rejects_out_of_bounds_line_numbers() {
        let buffer = EditorBuffer::from_text("only".to_string());

        assert_eq!(
            buffer.line(1).unwrap_err(),
            EditorError::OutOfBounds { index: 1, len: 1 }
        );
        assert_eq!(
            buffer.line(99).unwrap_err(),
            EditorError::OutOfBounds { index: 99, len: 1 }
        );
    }

    #[test]
    fn undo_and_redo_walk_through_all_edit_types() {
        let buffer = EditorBuffer::from_text("hello".to_string());

        buffer.insert(5, " world".to_string()).unwrap();
        buffer.insert(11, "!".to_string()).unwrap();
        buffer.delete(0, 5).unwrap();
        assert_eq!(buffer.text().unwrap(), " world!");

        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "hello world!");
        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "hello world");
        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "hello");
        assert!(!buffer.undo().unwrap());
        assert!(!buffer.can_undo().unwrap());
        assert!(buffer.can_redo().unwrap());

        assert!(buffer.redo().unwrap());
        assert_eq!(buffer.text().unwrap(), "hello world");
        assert!(buffer.redo().unwrap());
        assert_eq!(buffer.text().unwrap(), "hello world!");
        assert!(buffer.redo().unwrap());
        assert_eq!(buffer.text().unwrap(), " world!");
        assert!(!buffer.redo().unwrap());
        assert!(!buffer.can_redo().unwrap());
        assert!(buffer.can_undo().unwrap());
    }

    #[test]
    fn undo_of_delete_restores_multiline_and_unicode_text() {
        let buffer = EditorBuffer::from_text("a😀\nβc".to_string());

        buffer.delete(1, 4).unwrap();
        assert_eq!(buffer.text().unwrap(), "ac");

        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "a😀\nβc");

        assert!(buffer.redo().unwrap());
        assert_eq!(buffer.text().unwrap(), "ac");
    }

    #[test]
    fn a_new_edit_clears_the_redo_stack() {
        let buffer = EditorBuffer::from_text("abc".to_string());

        buffer.insert(3, "d".to_string()).unwrap();
        assert!(buffer.undo().unwrap());
        assert!(buffer.can_redo().unwrap());

        buffer.insert(0, "X".to_string()).unwrap();

        assert_eq!(buffer.text().unwrap(), "Xabc");
        assert!(!buffer.can_redo().unwrap());
        assert!(!buffer.redo().unwrap());
        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "abc");
        assert!(!buffer.undo().unwrap());
    }

    #[test]
    fn edits_after_undo_are_fully_reversible() {
        let buffer = EditorBuffer::from_text("one\ntwo".to_string());

        buffer.insert(3, "!".to_string()).unwrap();
        buffer.undo().unwrap();
        buffer.delete(0, 3).unwrap();
        assert_eq!(buffer.text().unwrap(), "\ntwo");

        buffer.insert(0, "zero ".to_string()).unwrap();
        assert_eq!(buffer.text().unwrap(), "zero \ntwo");

        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "\ntwo");
        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "one\ntwo");
        assert!(!buffer.can_undo().unwrap());
    }

    #[test]
    fn save_and_open_round_trip_utf8_text() {
        let file = TempFile::new("round_trip");
        let original = "fn main() {\n    println!(\"héllo 😀 世界\");\n}\n";
        let buffer = EditorBuffer::from_text(original.to_string());

        buffer.save(file.as_string()).unwrap();
        assert_eq!(fs::read_to_string(&file.path).unwrap(), original);

        let reopened = EditorBuffer::open(file.as_string()).unwrap();
        assert_eq!(reopened.text().unwrap(), original);
        assert_eq!(reopened.line_count().unwrap(), 4);
        assert_eq!(reopened.line(1).unwrap(), "    println!(\"héllo 😀 世界\");");
        assert!(!reopened.can_undo().unwrap());
        assert!(!reopened.can_redo().unwrap());
    }

    #[test]
    fn save_overwrites_existing_file_and_keeps_undo_history() {
        let file = TempFile::new("overwrite");
        fs::write(&file.path, "old content").unwrap();
        let buffer = EditorBuffer::open(file.as_string()).unwrap();

        buffer.insert(3, "new".to_string()).unwrap();
        buffer.save(file.as_string()).unwrap();

        assert_eq!(fs::read_to_string(&file.path).unwrap(), "oldnew content");
        assert!(buffer.can_undo().unwrap());
        assert!(buffer.undo().unwrap());
        assert_eq!(buffer.text().unwrap(), "old content");
    }

    #[test]
    fn open_missing_file_returns_io_error() {
        let file = TempFile::new("missing");

        let error = EditorBuffer::open(file.as_string()).unwrap_err();

        assert!(matches!(error, EditorError::Io { .. }));
        assert!(error.to_string().starts_with("I/O error:"));
    }

    #[test]
    fn open_non_utf8_file_returns_io_error() {
        let file = TempFile::new("non_utf8");
        fs::write(&file.path, [0xff, 0xfe, 0xfd]).unwrap();

        let error = EditorBuffer::open(file.as_string()).unwrap_err();

        assert!(matches!(error, EditorError::Io { .. }));
    }

    #[test]
    fn save_to_invalid_path_returns_io_error() {
        let dir = TempFile::new("missing_dir");
        let missing_parent = dir
            .path
            .join("no_such_directory")
            .join("file.txt")
            .to_string_lossy()
            .into_owned();
        let buffer = EditorBuffer::from_text("data".to_string());

        let error = buffer.save(missing_parent).unwrap_err();

        assert!(matches!(error, EditorError::Io { .. }));
    }
}
