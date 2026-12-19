package com.example.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.example.ui.theme.CodeBlockTextLight
import com.example.ui.theme.SyntaxAnnotation
import com.example.ui.theme.SyntaxComment
import com.example.ui.theme.SyntaxFunction
import com.example.ui.theme.SyntaxKeyword
import com.example.ui.theme.SyntaxNumber
import com.example.ui.theme.SyntaxPunctuation
import com.example.ui.theme.SyntaxString
import com.example.ui.theme.SyntaxType

private val COMMON_KEYWORDS = setOf(
    // Kotlin / Java
    "package", "import", "class", "interface", "object", "fun", "val", "var", "const",
    "data", "sealed", "enum", "open", "abstract", "override", "private", "public",
    "protected", "internal", "companion", "suspend", "inline", "reified", "crossinline",
    "if", "else", "when", "for", "while", "do", "return", "break", "continue", "in", "is",
    "as", "try", "catch", "finally", "throw", "true", "false", "null", "this", "super",
    "new", "static", "void", "final", "extends", "implements", "throws", "lateinit", "by",
    // Python
    "def", "lambda", "elif", "except", "raise", "with", "yield", "async", "await", "pass",
    "from", "and", "or", "not", "None", "True", "False", "self", "global", "nonlocal",
    // JS / TS
    "function", "let", "export", "default", "typeof", "instanceof", "undefined", "type",
    "switch", "case", "of", "delete", "require",
    // SQL
    "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE",
    "CREATE", "TABLE", "ALTER", "DROP", "JOIN", "INNER", "LEFT", "RIGHT", "ON", "AND",
    "OR", "NOT", "NULL", "ORDER", "BY", "GROUP", "LIMIT", "DESC", "ASC", "AS", "DISTINCT",
    "select", "from", "where", "insert", "into", "values", "update", "create", "table",
    "join", "left", "right", "inner", "order", "group", "limit", "desc", "asc", "distinct",
    // Go / Rust / C / Swift / Shell
    "func", "struct", "impl", "trait", "mut", "pub", "use", "mod", "fn", "match", "echo",
    "fi", "then", "done", "esac", "export", "guard", "defer", "range", "go", "chan",
)

private val HASH_COMMENT_LANGS = setOf(
    "python", "py", "bash", "sh", "shell", "zsh", "yaml", "yml", "toml", "ruby", "rb", "r",
    "dockerfile", "makefile", "ini", "conf",
)

private val SQL_LANGS = setOf("sql", "postgresql", "postgres", "mysql", "sqlite")

private val MARKUP_LANGS = setOf("xml", "html", "svg", "xhtml", "jsx", "tsx")

fun highlightCode(code: String, language: String): AnnotatedString {
    val lang = language.trim().lowercase()
    return when {
        lang == "json" -> highlightJson(code)
        lang in MARKUP_LANGS -> highlightMarkup(code)
        else -> highlightGenericCode(
            code = code,
            hashComments = lang in HASH_COMMENT_LANGS,
            sqlComments = lang in SQL_LANGS,
        )
    }
}

private fun highlightGenericCode(
    code: String,
    hashComments: Boolean,
    sqlComments: Boolean,
): AnnotatedString = buildAnnotatedString {
    val n = code.length
    var i = 0
    while (i < n) {
        val c = code[i]
        when {
            // Single-line // comment
            c == '/' && i + 1 < n && code[i + 1] == '/' -> {
                val end = code.indexOf('\n', i).let { if (it == -1) n else it }
                withStyle(SpanStyle(color = SyntaxComment, fontStyle = FontStyle.Italic)) {
                    append(code.substring(i, end))
                }
                i = end
            }
            // Multi-line /* ... */ comment
            c == '/' && i + 1 < n && code[i + 1] == '*' -> {
                val end = code.indexOf("*/", i + 2).let { if (it == -1) n else it + 2 }
                withStyle(SpanStyle(color = SyntaxComment, fontStyle = FontStyle.Italic)) {
                    append(code.substring(i, end))
                }
                i = end
            }
            // Hash # comment (Python / Bash / YAML)
            hashComments && c == '#' -> {
                val end = code.indexOf('\n', i).let { if (it == -1) n else it }
                withStyle(SpanStyle(color = SyntaxComment, fontStyle = FontStyle.Italic)) {
                    append(code.substring(i, end))
                }
                i = end
            }
            // SQL -- comment
            sqlComments && c == '-' && i + 1 < n && code[i + 1] == '-' -> {
                val end = code.indexOf('\n', i).let { if (it == -1) n else it }
                withStyle(SpanStyle(color = SyntaxComment, fontStyle = FontStyle.Italic)) {
                    append(code.substring(i, end))
                }
                i = end
            }
            // Triple-quoted strings (""" or ''')
            (c == '"' || c == '\'') && i + 2 < n && code[i + 1] == c && code[i + 2] == c -> {
                val delim = code.substring(i, i + 3)
                val end = code.indexOf(delim, i + 3).let { if (it == -1) n else it + 3 }
                withStyle(SpanStyle(color = SyntaxString)) {
                    append(code.substring(i, end))
                }
                i = end
            }
            // String literals ("...", '...', `...`)
            c == '"' || c == '\'' || c == '`' -> {
                var j = i + 1
                while (j < n) {
                    if (code[j] == '\\' && j + 1 < n) {
                        j += 2
                        continue
                    }
                    if (code[j] == c) {
                        j++
                        break
                    }
                    if (code[j] == '\n' && c != '`') break
                    j++
                }
                withStyle(SpanStyle(color = SyntaxString)) {
                    append(code.substring(i, j))
                }
                i = j
            }
            // Annotations / decorators (@Composable, @Keep, @Override)
            c == '@' && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '_') -> {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_')) j++
                withStyle(SpanStyle(color = SyntaxAnnotation)) {
                    append(code.substring(i, j))
                }
                i = j
            }
            // Numeric literals (hex, floats, longs, ints)
            c.isDigit() -> {
                var j = i
                if (c == '0' && j + 1 < n && (code[j + 1] == 'x' || code[j + 1] == 'X')) {
                    j += 2
                    while (j < n && (code[j].isDigit() || code[j] in 'a'..'f' || code[j] in 'A'..'F' || code[j] == '_')) j++
                } else {
                    while (j < n && (code[j].isDigit() || code[j] == '.' || code[j] == '_')) j++
                    if (j < n && code[j] in setOf('L', 'l', 'f', 'F', 'd', 'D')) j++
                }
                withStyle(SpanStyle(color = SyntaxNumber)) {
                    append(code.substring(i, j))
                }
                i = j
            }
            // Identifiers, keywords, types, and function calls
            c.isLetter() || c == '_' -> {
                var j = i
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_')) j++
                val word = code.substring(i, j)
                val nextChar = if (j < n) code[j] else '\u0000'
                val style = when {
                    word in COMMON_KEYWORDS -> SpanStyle(color = SyntaxKeyword, fontWeight = FontWeight.Medium)
                    nextChar == '(' -> SpanStyle(color = SyntaxFunction)
                    word[0].isUpperCase() && word.any { it.isLowerCase() } -> SpanStyle(color = SyntaxType)
                    else -> SpanStyle(color = CodeBlockTextLight)
                }
                withStyle(style) {
                    append(word)
                }
                i = j
            }
            // Punctuation & operators
            c in "(){}[].,:;+-*/%=<>!&|?^~" -> {
                withStyle(SpanStyle(color = SyntaxPunctuation)) {
                    append(c)
                }
                i++
            }
            else -> {
                append(c)
                i++
            }
        }
    }
}

private fun highlightJson(code: String): AnnotatedString = buildAnnotatedString {
    val n = code.length
    var i = 0
    while (i < n) {
        val c = code[i]
        when {
            c == '"' -> {
                var j = i + 1
                while (j < n) {
                    if (code[j] == '\\' && j + 1 < n) {
                        j += 2
                        continue
                    }
                    if (code[j] == '"') {
                        j++
                        break
                    }
                    j++
                }
                // Check if followed by ':' -> JSON key
                var k = j
                while (k < n && code[k].isWhitespace()) k++
                val isKey = k < n && code[k] == ':'
                withStyle(SpanStyle(color = if (isKey) SyntaxKeyword else SyntaxString)) {
                    append(code.substring(i, j))
                }
                i = j
            }
            c.isDigit() || (c == '-' && i + 1 < n && code[i + 1].isDigit()) -> {
                var j = i + 1
                while (j < n && (code[j].isDigit() || code[j] in ".eE+-")) j++
                withStyle(SpanStyle(color = SyntaxNumber)) {
                    append(code.substring(i, j))
                }
                i = j
            }
            c.isLetter() -> {
                var j = i
                while (j < n && code[j].isLetter()) j++
                val word = code.substring(i, j)
                val color = if (word in setOf("true", "false", "null")) SyntaxType else CodeBlockTextLight
                withStyle(SpanStyle(color = color, fontWeight = FontWeight.Medium)) {
                    append(word)
                }
                i = j
            }
            c in "{}[]:," -> {
                withStyle(SpanStyle(color = SyntaxPunctuation)) { append(c) }
                i++
            }
            else -> {
                append(c)
                i++
            }
        }
    }
}

private fun highlightMarkup(code: String): AnnotatedString = buildAnnotatedString {
    val n = code.length
    var i = 0
    while (i < n) {
        val c = code[i]
        when {
            code.startsWith("<!--", i) -> {
                val end = code.indexOf("-->", i + 4).let { if (it == -1) n else it + 3 }
                withStyle(SpanStyle(color = SyntaxComment, fontStyle = FontStyle.Italic)) {
                    append(code.substring(i, end))
                }
                i = end
            }
            c == '<' -> {
                val end = code.indexOf('>', i + 1).let { if (it == -1) n else it + 1 }
                val tag = code.substring(i, end)
                appendHighlightedTag(tag)
                i = end
            }
            else -> {
                withStyle(SpanStyle(color = CodeBlockTextLight)) { append(c) }
                i++
            }
        }
    }
}

private fun AnnotatedString.Builder.appendHighlightedTag(tag: String) {
    val n = tag.length
    var i = 0
    var seenTagName = false
    while (i < n) {
        val c = tag[i]
        when {
            c in "<>/" || c == '=' -> {
                withStyle(SpanStyle(color = SyntaxPunctuation)) { append(c) }
                i++
            }
            c == '"' || c == '\'' -> {
                var j = i + 1
                while (j < n && tag[j] != c) j++
                if (j < n) j++
                withStyle(SpanStyle(color = SyntaxString)) { append(tag.substring(i, j)) }
                i = j
            }
            c.isLetter() || c == '_' || c == ':' -> {
                var j = i
                while (j < n && (tag[j].isLetterOrDigit() || tag[j] in "_:-.")) j++
                val word = tag.substring(i, j)
                if (!seenTagName) {
                    seenTagName = true
                    withStyle(SpanStyle(color = SyntaxKeyword, fontWeight = FontWeight.Medium)) { append(word) }
                } else {
                    withStyle(SpanStyle(color = SyntaxAnnotation)) { append(word) }
                }
                i = j
            }
            else -> {
                append(c)
                i++
            }
        }
    }
}
