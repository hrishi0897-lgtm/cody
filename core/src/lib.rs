//! Cross-platform text-editor engine for Cody Editor.
//!
//! The crate contains no Android-specific code. It exposes a small object API
//! through UniFFI's proc-macro scaffolding, and can be tested on any platform
//! with `cargo test`.

use std::fmt;
use std::fs;
use std::sync::{Arc, Mutex, MutexGuard};

use ropey::Rope;
use tree_sitter::{
    InputEdit, Language, Parser, Point, Query, QueryCursor, StreamingIterator, Tree,
};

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
    /// A tree-sitter grammar or highlight query could not be loaded.
    Parse { reason: String },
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
            Self::Parse { reason } => write!(f, "syntax highlighting error: {reason}"),
            Self::Poisoned => write!(f, "editor buffer is unavailable after an internal panic"),
        }
    }
}

impl std::error::Error for EditorError {}

/// A syntax-highlighting category understood by the Android editor theme.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TokenKind {
    Keyword,
    String,
    Comment,
    Number,
    Function,
    Type,
    Operator,
    Punctuation,
    Plain,
}

/// Half-open UTF-16 offsets into the complete buffer, plus a token category.
///
/// Kotlin strings and Compose text offsets are UTF-16 code units, so these
/// offsets can be applied directly to the editor's `AnnotatedString`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HighlightSpan {
    pub start: u64,
    pub end: u64,
    pub kind: TokenKind,
}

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

/// Languages with bundled tree-sitter grammars.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum LanguageId {
    Plain,
    Python,
    Rust,
    JavaScript,
    Json,
    Html,
    Markdown,
}

impl LanguageId {
    fn from_path(path: &str) -> Self {
        let file_name = path
            .rsplit(|character| character == '/' || character == '\\')
            .next()
            .unwrap_or(path);
        let file_name = file_name
            .split(|character| character == '?' || character == '#')
            .next()
            .unwrap_or(file_name);
        let extension = file_name
            .rsplit_once('.')
            .map(|(_, extension)| extension.to_ascii_lowercase())
            .unwrap_or_default();

        match extension.as_str() {
            "py" | "pyw" => Self::Python,
            "rs" => Self::Rust,
            "js" | "mjs" | "cjs" | "jsx" => Self::JavaScript,
            "json" => Self::Json,
            "html" | "htm" => Self::Html,
            "md" | "markdown" | "mdown" | "mkd" => Self::Markdown,
            _ => Self::Plain,
        }
    }

    fn display_name(self) -> &'static str {
        match self {
            Self::Plain => "Plain Text",
            Self::Python => "Python",
            Self::Rust => "Rust",
            Self::JavaScript => "JavaScript",
            Self::Json => "JSON",
            Self::Html => "HTML",
            Self::Markdown => "Markdown",
        }
    }

    fn language(self) -> Option<Language> {
        match self {
            Self::Plain => None,
            Self::Python => Some(tree_sitter_python::LANGUAGE.into()),
            Self::Rust => Some(tree_sitter_rust::LANGUAGE.into()),
            Self::JavaScript => Some(tree_sitter_javascript::LANGUAGE.into()),
            Self::Json => Some(tree_sitter_json::LANGUAGE.into()),
            Self::Html => Some(tree_sitter_html::LANGUAGE.into()),
            Self::Markdown => Some(tree_sitter_md::LANGUAGE.into()),
        }
    }

    fn highlights_query(self) -> Option<&'static str> {
        match self {
            Self::Plain => None,
            Self::Python => Some(tree_sitter_python::HIGHLIGHTS_QUERY),
            Self::Rust => Some(tree_sitter_rust::HIGHLIGHTS_QUERY),
            Self::JavaScript => Some(tree_sitter_javascript::HIGHLIGHT_QUERY),
            Self::Json => Some(tree_sitter_json::HIGHLIGHTS_QUERY),
            Self::Html => Some(tree_sitter_html::HIGHLIGHTS_QUERY),
            Self::Markdown => Some(tree_sitter_md::HIGHLIGHT_QUERY_BLOCK),
        }
    }
}

/// Mutable buffer state guarded by [`EditorBuffer`]'s mutex.
struct BufferState {
    rope: Rope,
    undo_stack: Vec<Edit>,
    redo_stack: Vec<Edit>,
    language: LanguageId,
    parser: Option<Parser>,
    tree: Option<Tree>,
    query: Option<Query>,
    utf16_line_starts: Option<Vec<u64>>,
}

impl BufferState {
    fn new(rope: Rope) -> Self {
        Self {
            rope,
            undo_stack: Vec::new(),
            redo_stack: Vec::new(),
            language: LanguageId::Plain,
            parser: None,
            tree: None,
            query: None,
            utf16_line_starts: None,
        }
    }

    fn set_language(&mut self, language: LanguageId) -> Result<(), EditorError> {
        if self.language == language {
            return Ok(());
        }

        self.parser = None;
        self.tree = None;
        self.query = None;
        self.utf16_line_starts = None;

        let Some(grammar) = language.language() else {
            self.language = LanguageId::Plain;
            return Ok(());
        };
        let query_source = language.highlights_query().ok_or_else(|| EditorError::Parse {
            reason: format!("no highlight query for {}", language.display_name()),
        })?;

        let mut parser = Parser::new();
        parser
            .set_language(&grammar)
            .map_err(|error| EditorError::Parse {
                reason: format!("failed to load {} grammar: {error}", language.display_name()),
            })?;
        let query = Query::new(&grammar, query_source).map_err(|error| EditorError::Parse {
            reason: format!(
                "failed to compile {} highlight query: {error}",
                language.display_name()
            ),
        })?;
        let text = self.rope.to_string();
        let tree = parser.parse(&text, None);

        self.language = language;
        self.parser = Some(parser);
        self.query = Some(query);
        self.tree = tree;
        Ok(())
    }

    fn insert(&mut self, char_index: u64, text: String) -> Result<(), EditorError> {
        let len = self.rope.len_chars();
        let index = checked_index(char_index, len)?;
        if text.is_empty() {
            return Ok(());
        }

        let tree_edit = insertion_edit(&self.rope, index, &text);
        self.rope.insert(index, &text);
        self.undo_stack.push(Edit {
            char_index: index,
            removed: String::new(),
            inserted: text,
        });
        self.redo_stack.clear();
        self.utf16_line_starts = None;
        self.reparse(tree_edit);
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
        let tree_edit = deletion_edit(&self.rope, start_index, end_index);
        let removed = self.rope.slice(start_index..end_index).to_string();
        self.rope.remove(start_index..end_index);
        self.undo_stack.push(Edit {
            char_index: start_index,
            removed,
            inserted: String::new(),
        });
        self.redo_stack.clear();
        self.utf16_line_starts = None;
        self.reparse(tree_edit);
        Ok(())
    }

    fn undo(&mut self) -> bool {
        let Some(edit) = self.undo_stack.pop() else {
            return false;
        };
        let tree_edit = undo_edit(&self.rope, &edit);
        edit.undo(&mut self.rope);
        self.redo_stack.push(edit);
        self.utf16_line_starts = None;
        self.reparse(tree_edit);
        true
    }

    fn redo(&mut self) -> bool {
        let Some(edit) = self.redo_stack.pop() else {
            return false;
        };
        let tree_edit = redo_edit(&self.rope, &edit);
        edit.redo(&mut self.rope);
        self.undo_stack.push(edit);
        self.utf16_line_starts = None;
        self.reparse(tree_edit);
        true
    }

    /// Applies a tree edit to the previous tree and incrementally re-parses.
    fn reparse(&mut self, edit: InputEdit) {
        let Some(mut parser) = self.parser.take() else {
            self.tree = None;
            return;
        };
        let mut old_tree = self.tree.take();
        if let Some(tree) = old_tree.as_mut() {
            tree.edit(&edit);
        }
        let text = self.rope.to_string();
        let new_tree = parser.parse(&text, old_tree.as_ref());
        self.parser = Some(parser);
        self.tree = new_tree;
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

    fn highlights(
        &mut self,
        start_line: u64,
        end_line: u64,
    ) -> Result<Vec<HighlightSpan>, EditorError> {
        let line_count = self.line_count();
        if line_count == 0 {
            return Ok(Vec::new());
        }

        let start_line = start_line.min(line_count - 1);
        let end_line = end_line.min(line_count - 1);
        if start_line > end_line {
            return Ok(Vec::new());
        }

        self.ensure_utf16_line_starts();

        let Some(tree) = self.tree.as_ref() else {
            return Ok(Vec::new());
        };
        let Some(query) = self.query.as_ref() else {
            return Ok(Vec::new());
        };

        let start_char = self.rope.line_to_char(start_line as usize);
        let end_char = if (end_line as usize) + 1 < self.rope.len_lines() {
            self.rope.line_to_char(end_line as usize + 1)
        } else {
            self.rope.len_chars()
        };
        let byte_start = self.rope.char_to_byte(start_char);
        let byte_end = self.rope.char_to_byte(end_char);
        if byte_end <= byte_start {
            return Ok(Vec::new());
        }

        let text = self.rope.to_string();
        let mut cursor = QueryCursor::new();
        let mut matches = cursor.matches(query, tree.root_node(), text.as_bytes());
        matches.set_byte_range(byte_start..byte_end);

        let mut raw_spans: Vec<(usize, usize, TokenKind)> = Vec::new();
        while let Some(query_match) = matches.next() {
            for capture in query_match.captures() {
                let capture_name = query
                    .capture_names()
                    .get(capture.index as usize)
                    .copied()
                    .unwrap_or_default();
                let node_kind = capture.node.kind();
                let kind = if matches!(
                    node_kind,
                    "integer" | "float" | "number" | "integer_literal" | "float_literal"
                ) {
                    Some(TokenKind::Number)
                } else {
                    token_kind_for_capture(capture_name)
                };
                let Some(kind) = kind else {
                    continue;
                };

                let node_start = capture.node.start_byte();
                let node_end = capture.node.end_byte();
                if node_end <= byte_start || node_start >= byte_end {
                    continue;
                }
                let start = node_start.max(byte_start);
                let end = node_end.min(byte_end);
                if start < end {
                    raw_spans.push((start, end, kind));
                }
            }
        }

        raw_spans.sort_by(|left, right| {
            left.0
                .cmp(&right.0)
                .then_with(|| right.1.cmp(&left.1))
                .then_with(|| token_priority(left.2).cmp(&token_priority(right.2)))
        });

        let mut merged: Vec<(usize, usize, TokenKind)> = Vec::new();
        for (start, end, kind) in raw_spans {
            if let Some(last) = merged.last_mut() {
                if last.2 == kind && start <= last.1 {
                    last.1 = last.1.max(end);
                    continue;
                }
            }
            merged.push((start, end, kind));
        }

        let line_starts = self
            .utf16_line_starts
            .as_ref()
            .expect("UTF-16 line starts should be initialized");
        Ok(merged
            .into_iter()
            .map(|(start, end, kind)| HighlightSpan {
                start: byte_to_utf16(&self.rope, line_starts, start),
                end: byte_to_utf16(&self.rope, line_starts, end),
                kind,
            })
            .collect())
    }

    fn ensure_utf16_line_starts(&mut self) {
        if self.utf16_line_starts.is_none() {
            self.utf16_line_starts = Some(build_utf16_line_starts(&self.rope));
        }
    }
}

fn token_kind_for_capture(capture_name: &str) -> Option<TokenKind> {
    let name = capture_name.trim_start_matches('@');

    if name == "string.special.key" || name == "text.title" || name == "tag" {
        return Some(TokenKind::Type);
    }
    if name == "text.literal" || name == "text.uri" {
        return Some(TokenKind::String);
    }
    if name == "text.reference" || name == "attribute" {
        return Some(TokenKind::Function);
    }

    if name.starts_with("comment") {
        Some(TokenKind::Comment)
    } else if name.starts_with("string") || name == "escape" || name.starts_with("char") {
        Some(TokenKind::String)
    } else if name.starts_with("constant.numeric") || name.starts_with("number") {
        Some(TokenKind::Number)
    } else if name.starts_with("keyword")
        || name.starts_with("constant")
        || name.starts_with("boolean")
    {
        Some(TokenKind::Keyword)
    } else if name.starts_with("function")
        || name.starts_with("constructor")
        || name.starts_with("property")
    {
        Some(TokenKind::Function)
    } else if name.starts_with("type")
        || name.starts_with("class")
        || name.starts_with("struct")
        || name.starts_with("enum")
        || name.starts_with("interface")
    {
        Some(TokenKind::Type)
    } else if name.starts_with("operator") {
        Some(TokenKind::Operator)
    } else if name.starts_with("punctuation") {
        Some(TokenKind::Punctuation)
    } else {
        None
    }
}

/// Lower values are applied first by Kotlin, so more specific tokens win
/// visually when captures overlap.
fn token_priority(kind: TokenKind) -> u8 {
    match kind {
        TokenKind::Plain => 0,
        TokenKind::Punctuation => 1,
        TokenKind::Operator => 2,
        TokenKind::Keyword => 3,
        TokenKind::Type => 4,
        TokenKind::Function => 5,
        TokenKind::Number => 6,
        TokenKind::String => 7,
        TokenKind::Comment => 8,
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

fn point_at_char(rope: &Rope, char_index: usize) -> Point {
    let byte_index = rope.char_to_byte(char_index);
    let line = rope.char_to_line(char_index);
    let line_start_char = rope.line_to_char(line);
    let line_start_byte = rope.char_to_byte(line_start_char);
    Point {
        row: line,
        column: byte_index - line_start_byte,
    }
}

fn insertion_end(start: Point, start_byte: usize, text: &str) -> (usize, Point) {
    let mut row = start.row;
    let mut column = start.column;
    for byte in text.bytes() {
        if byte == b'\n' {
            row += 1;
            column = 0;
        } else {
            column += 1;
        }
    }
    (start_byte + text.len(), Point { row, column })
}

fn insertion_edit(rope: &Rope, char_index: usize, text: &str) -> InputEdit {
    let start_byte = rope.char_to_byte(char_index);
    let start_position = point_at_char(rope, char_index);
    let (new_end_byte, new_end_position) = insertion_end(start_position, start_byte, text);
    InputEdit {
        start_byte,
        old_end_byte: start_byte,
        new_end_byte,
        start_position,
        old_end_position: start_position,
        new_end_position,
    }
}

fn deletion_edit(rope: &Rope, start: usize, end: usize) -> InputEdit {
    let start_byte = rope.char_to_byte(start);
    let old_end_byte = rope.char_to_byte(end);
    let start_position = point_at_char(rope, start);
    let old_end_position = point_at_char(rope, end);
    InputEdit {
        start_byte,
        old_end_byte,
        new_end_byte: start_byte,
        start_position,
        old_end_position,
        new_end_position: start_position,
    }
}

fn undo_edit(rope: &Rope, edit: &Edit) -> InputEdit {
    let start_byte = rope.char_to_byte(edit.char_index);
    let start_position = point_at_char(rope, edit.char_index);
    let inserted_len = edit.inserted.chars().count();
    let old_end_byte = rope.char_to_byte(edit.char_index + inserted_len);
    let old_end_position = point_at_char(rope, edit.char_index + inserted_len);
    let (new_end_byte, new_end_position) =
        insertion_end(start_position, start_byte, &edit.removed);
    InputEdit {
        start_byte,
        old_end_byte,
        new_end_byte,
        start_position,
        old_end_position,
        new_end_position,
    }
}

fn redo_edit(rope: &Rope, edit: &Edit) -> InputEdit {
    let start_byte = rope.char_to_byte(edit.char_index);
    let start_position = point_at_char(rope, edit.char_index);
    let removed_len = edit.removed.chars().count();
    let old_end_byte = rope.char_to_byte(edit.char_index + removed_len);
    let old_end_position = point_at_char(rope, edit.char_index + removed_len);
    let (new_end_byte, new_end_position) =
        insertion_end(start_position, start_byte, &edit.inserted);
    InputEdit {
        start_byte,
        old_end_byte,
        new_end_byte,
        start_position,
        old_end_position,
        new_end_position,
    }
}

fn build_utf16_line_starts(rope: &Rope) -> Vec<u64> {
    let mut starts = Vec::with_capacity(rope.len_lines());
    starts.push(0);
    let mut utf16_units = 0u64;
    for character in rope.chars() {
        utf16_units += character.len_utf16() as u64;
        if character == '\n' {
            starts.push(utf16_units);
        }
    }
    starts
}

fn byte_to_utf16(rope: &Rope, line_starts: &[u64], byte_index: usize) -> u64 {
    let char_index = rope.byte_to_char(byte_index);
    let line = rope.char_to_line(char_index);
    let line_start_char = rope.line_to_char(line);
    let base = line_starts.get(line).copied().unwrap_or(0);
    let extra: usize = rope
        .slice(line_start_char..char_index)
        .chars()
        .map(char::len_utf16)
        .sum();
    base + extra as u64
}

/// A UTF-8 text buffer with undo/redo history and tree-sitter highlighting.
///
/// All edit indices are **Unicode scalar indices** (Rust `char` positions), not
/// UTF-8 byte offsets and not UTF-16 code units. Highlight spans returned by
/// [`EditorBuffer::highlights`] are UTF-16 code-unit offsets, matching Kotlin
/// strings and Compose text. The buffer is safe to share between threads.
#[derive(uniffi::Object)]
pub struct EditorBuffer {
    state: Mutex<BufferState>,
}

#[uniffi::export]
impl EditorBuffer {
    /// Creates an empty buffer with no syntax highlighting.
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
    ///
    /// The language is detected from the path extension.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, EditorError> {
        let text = fs::read_to_string(&path).map_err(|error| EditorError::Io {
            reason: format!("failed to open '{path}': {error}"),
        })?;
        let buffer = Self::from_text(text);
        buffer.set_language_from_path(path)?;
        Ok(buffer)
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

    /// Selects a tree-sitter language from a file path or safe display name.
    ///
    /// Unknown extensions fall back to plain text. Returns the display name of
    /// the selected language.
    pub fn set_language_from_path(&self, path: String) -> Result<String, EditorError> {
        let language = LanguageId::from_path(&path);
        self.lock()?.set_language(language)?;
        Ok(language.display_name().to_string())
    }

    /// Returns the display name of the active language.
    pub fn language_name(&self) -> Result<String, EditorError> {
        Ok(self.lock()?.language.display_name().to_string())
    }

    /// Returns highlight spans intersecting the inclusive line range.
    ///
    /// Offsets are absolute UTF-16 code-unit offsets into the full buffer.
    /// Empty results mean plain text or no tree-sitter tokens in the range.
    pub fn highlights(
        &self,
        start_line: u64,
        end_line: u64,
    ) -> Result<Vec<HighlightSpan>, EditorError> {
        self.lock()?.highlights(start_line, end_line)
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

    fn with_language(text: &str, path: &str) -> Arc<EditorBuffer> {
        let buffer = EditorBuffer::from_text(text.to_string());
        buffer
            .set_language_from_path(path.to_string())
            .expect("language should load");
        buffer
    }

    fn all_highlights(buffer: &EditorBuffer) -> Vec<HighlightSpan> {
        buffer
            .highlights(0, buffer.line_count().unwrap() - 1)
            .expect("highlighting should succeed")
    }

    fn char_index_for_utf16(text: &str, target: u64) -> usize {
        let mut utf16_units = 0u64;
        for (byte_index, character) in text.char_indices() {
            if utf16_units >= target {
                return byte_index;
            }
            utf16_units += character.len_utf16() as u64;
        }
        text.len()
    }

    fn text_for_span<'a>(text: &'a str, span: &HighlightSpan) -> &'a str {
        let start = char_index_for_utf16(text, span.start);
        let end = char_index_for_utf16(text, span.end);
        &text[start..end]
    }

    fn has_span(text: &str, spans: &[HighlightSpan], kind: TokenKind, token: &str) -> bool {
        spans
            .iter()
            .any(|span| span.kind == kind && text_for_span(text, span) == token)
    }

    fn tree_has_no_errors(buffer: &EditorBuffer) -> bool {
        let state = buffer.lock().unwrap();
        state
            .tree
            .as_ref()
            .map(|tree| !tree.root_node().has_error())
            .unwrap_or(false)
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
        assert_eq!(buffer.language_name().unwrap(), "Plain Text");
        assert!(all_highlights(&buffer).is_empty());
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

        let error = EditorBuffer::open(file.as_string())
            .err()
            .expect("open should fail");

        assert!(matches!(error, EditorError::Io { .. }));
        assert!(error.to_string().starts_with("I/O error:"));
    }

    #[test]
    fn open_non_utf8_file_returns_io_error() {
        let file = TempFile::new("non_utf8");
        fs::write(&file.path, [0xff, 0xfe, 0xfd]).unwrap();

        let error = EditorBuffer::open(file.as_string())
            .err()
            .expect("open should fail");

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

    #[test]
    fn language_detection_uses_file_extension_with_plain_fallback() {
        let cases = [
            ("script.py", "Python"),
            ("lib.rs", "Rust"),
            ("app.js", "JavaScript"),
            ("app.jsx", "JavaScript"),
            ("data.json", "JSON"),
            ("index.html", "HTML"),
            ("notes.md", "Markdown"),
            ("README", "Plain Text"),
            ("notes.txt", "Plain Text"),
        ];

        for (path, expected) in cases {
            let buffer = EditorBuffer::from_text(String::new());
            assert_eq!(
                buffer.set_language_from_path(path.to_string()).unwrap(),
                expected,
                "unexpected language for {path}"
            );
            assert_eq!(buffer.language_name().unwrap(), expected);
        }
    }

    #[test]
    fn python_highlights_keywords_functions_strings_comments_and_operators() {
        let text = "def greet(name):\n    # say hello\n    return \"hello \" + name\n";
        let buffer = with_language(text, "sample.py");
        let spans = all_highlights(&buffer);

        assert!(has_span(text, &spans, TokenKind::Keyword, "def"));
        assert!(has_span(text, &spans, TokenKind::Keyword, "return"));
        assert!(has_span(text, &spans, TokenKind::Function, "greet"));
        assert!(has_span(text, &spans, TokenKind::Comment, "# say hello"));
        assert!(has_span(text, &spans, TokenKind::String, "\"hello \""));
        assert!(has_span(text, &spans, TokenKind::Operator, "+"));
        assert!(tree_has_no_errors(&buffer));
    }

    #[test]
    fn rust_highlights_keywords_functions_types_numbers_strings_and_comments() {
        let text = "fn main() {\n    let value: i32 = 42;\n    // a comment\n    println!(\"hi\");\n}\n";
        let buffer = with_language(text, "sample.rs");
        let spans = all_highlights(&buffer);

        assert!(has_span(text, &spans, TokenKind::Keyword, "fn"));
        assert!(has_span(text, &spans, TokenKind::Keyword, "let"));
        assert!(has_span(text, &spans, TokenKind::Function, "main"));
        assert!(has_span(text, &spans, TokenKind::Type, "i32"));
        assert!(has_span(text, &spans, TokenKind::Number, "42"));
        assert!(has_span(text, &spans, TokenKind::Comment, "// a comment"));
        assert!(has_span(text, &spans, TokenKind::String, "\"hi\""));
        assert!(tree_has_no_errors(&buffer));
    }

    #[test]
    fn json_highlights_keys_values_numbers_and_booleans() {
        let text = "{\"name\": \"cody\", \"count\": 42, \"ok\": true}";
        let buffer = with_language(text, "sample.json");
        let spans = all_highlights(&buffer);

        assert!(has_span(text, &spans, TokenKind::Type, "\"name\""));
        assert!(has_span(text, &spans, TokenKind::String, "\"cody\""));
        assert!(has_span(text, &spans, TokenKind::Number, "42"));
        assert!(has_span(text, &spans, TokenKind::Keyword, "true"));
        assert!(tree_has_no_errors(&buffer));
    }

    #[test]
    fn all_bundled_grammars_load_and_highlight() {
        let cases = [
            ("sample.py", "def f():\n    return 1\n"),
            ("sample.rs", "fn main() { let x = 1; }\n"),
            ("sample.js", "const answer = 42;\n"),
            ("sample.json", "{\"answer\": 42}\n"),
            ("sample.html", "<main id=\"app\">hello</main>\n"),
            ("sample.md", "# Title\n\n```rust\nfn main() {}\n```\n"),
        ];

        for (path, text) in cases {
            let buffer = with_language(text, path);
            let spans = all_highlights(&buffer);
            assert!(
                !spans.is_empty(),
                "expected highlight spans for {path}, got none"
            );
            assert!(tree_has_no_errors(&buffer), "parse errors in {path}");
        }
    }

    #[test]
    fn incremental_reparse_after_insert_and_delete() {
        let buffer = with_language("def value():\n    return 1\n", "sample.py");
        assert!(has_span(
            &buffer.text().unwrap(),
            &all_highlights(&buffer),
            TokenKind::Keyword,
            "def"
        ));

        let comment = "# émoji 😀\n";
        buffer.insert(0, comment.to_string()).unwrap();
        let text = buffer.text().unwrap();
        let spans = all_highlights(&buffer);
        assert!(has_span(&text, &spans, TokenKind::Comment, "# émoji 😀"));
        assert!(has_span(&text, &spans, TokenKind::Number, "1"));
        assert!(tree_has_no_errors(&buffer));

        let comment_chars = comment.chars().count() as u64;
        buffer.delete(0, comment_chars).unwrap();
        let text = buffer.text().unwrap();
        let spans = all_highlights(&buffer);
        assert!(!has_span(&text, &spans, TokenKind::Comment, "# émoji 😀"));
        assert!(has_span(&text, &spans, TokenKind::Keyword, "def"));
        assert!(tree_has_no_errors(&buffer));
    }

    #[test]
    fn incremental_reparse_survives_undo_and_redo() {
        let buffer = with_language("def value():\n    return 1\n", "sample.py");
        let comment = "# undo 😀\n";

        buffer.insert(0, comment.to_string()).unwrap();
        assert!(has_span(
            &buffer.text().unwrap(),
            &all_highlights(&buffer),
            TokenKind::Comment,
            "# undo 😀"
        ));
        assert!(tree_has_no_errors(&buffer));

        assert!(buffer.undo().unwrap());
        let text = buffer.text().unwrap();
        let spans = all_highlights(&buffer);
        assert!(!has_span(&text, &spans, TokenKind::Comment, "# undo 😀"));
        assert!(has_span(&text, &spans, TokenKind::Number, "1"));
        assert!(tree_has_no_errors(&buffer));

        assert!(buffer.redo().unwrap());
        let text = buffer.text().unwrap();
        let spans = all_highlights(&buffer);
        assert!(has_span(&text, &spans, TokenKind::Comment, "# undo 😀"));
        assert!(has_span(&text, &spans, TokenKind::Number, "1"));
        assert!(tree_has_no_errors(&buffer));
    }

    #[test]
    fn emoji_and_non_ascii_offsets_are_utf16() {
        let text = "# héllo 😀\ndef greet():\n    return \"café 🚀\"\n";
        let buffer = with_language(text, "sample.py");
        let spans = all_highlights(&buffer);

        assert!(has_span(text, &spans, TokenKind::Comment, "# héllo 😀"));
        assert!(has_span(text, &spans, TokenKind::String, "\"café 🚀\""));

        let greet_byte = text.find("greet").unwrap();
        let expected_start = text[..greet_byte].encode_utf16().count() as u64;
        let greet_span = spans
            .iter()
            .find(|span| span.kind == TokenKind::Function && text_for_span(text, span) == "greet")
            .expect("function name span");
        assert_eq!(greet_span.start, expected_start);

        let string_start_byte = text.find("\"café").unwrap();
        let expected_string_start = text[..string_start_byte].encode_utf16().count() as u64;
        let string_span = spans
            .iter()
            .find(|span| span.kind == TokenKind::String && text_for_span(text, span) == "\"café 🚀\"")
            .expect("string span");
        assert_eq!(string_span.start, expected_string_start);
        assert_eq!(
            string_span.end,
            expected_string_start + "\"café 🚀\"".encode_utf16().count() as u64
        );
    }

    #[test]
    fn highlight_requests_are_limited_to_the_requested_line_range() {
        let text = "def first():\n    return 1\ndef second():\n    return 2\n";
        let buffer = with_language(text, "sample.py");
        let spans = buffer.highlights(3, 3).unwrap();

        assert!(has_span(text, &spans, TokenKind::Number, "2"));
        assert!(!has_span(text, &spans, TokenKind::Number, "1"));
        assert!(!has_span(text, &spans, TokenKind::Keyword, "def"));
    }

    #[test]
    fn plain_text_fallback_has_no_highlight_spans() {
        let buffer = EditorBuffer::from_text("def not_python_or_is_it():\n".to_string());

        assert_eq!(buffer.language_name().unwrap(), "Plain Text");
        assert!(all_highlights(&buffer).is_empty());
    }

    #[test]
    fn multiple_buffers_keep_independent_text_and_history() {
        let first = EditorBuffer::from_text("alpha".to_string());
        let second = EditorBuffer::from_text("beta".to_string());

        first.insert(5, " one".to_string()).unwrap();
        second.delete(0, 1).unwrap();

        assert_eq!(first.text().unwrap(), "alpha one");
        assert_eq!(second.text().unwrap(), "eta");

        assert!(first.undo().unwrap());
        assert_eq!(first.text().unwrap(), "alpha");
        assert_eq!(second.text().unwrap(), "eta");
        assert!(second.can_undo().unwrap());

        assert!(second.undo().unwrap());
        assert_eq!(second.text().unwrap(), "beta");
        assert!(!first.can_undo().unwrap());
        assert!(!second.can_undo().unwrap());
    }

    #[test]
    fn multiple_buffers_keep_separate_languages_and_trees() {
        let python = with_language("def greet():\n    return 1\n", "one.py");
        let rust = with_language("fn main() { let x = 1; }\n", "two.rs");

        assert_eq!(python.language_name().unwrap(), "Python");
        assert_eq!(rust.language_name().unwrap(), "Rust");
        assert!(has_span(
            &python.text().unwrap(),
            &all_highlights(&python),
            TokenKind::Keyword,
            "def"
        ));
        assert!(has_span(
            &rust.text().unwrap(),
            &all_highlights(&rust),
            TokenKind::Keyword,
            "fn"
        ));

        python.insert(0, "# note\n".to_string()).unwrap();

        let python_text = python.text().unwrap();
        let rust_text = rust.text().unwrap();
        assert!(has_span(
            &python_text,
            &all_highlights(&python),
            TokenKind::Comment,
            "# note"
        ));
        assert!(!has_span(
            &rust_text,
            &all_highlights(&rust),
            TokenKind::Comment,
            "# note"
        ));
        assert!(tree_has_no_errors(&python));
        assert!(tree_has_no_errors(&rust));
    }

    #[test]
    fn undo_history_is_not_shared_between_buffers() {
        let first = EditorBuffer::from_text("a".to_string());
        let second = EditorBuffer::from_text("b".to_string());

        first.insert(1, "1".to_string()).unwrap();
        second.insert(1, "2".to_string()).unwrap();

        assert!(first.undo().unwrap());
        assert_eq!(first.text().unwrap(), "a");
        assert_eq!(second.text().unwrap(), "b2");

        assert!(second.undo().unwrap());
        assert_eq!(second.text().unwrap(), "b");
        assert!(!first.can_undo().unwrap());
        assert!(!second.can_undo().unwrap());
    }
}
