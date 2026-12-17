package com.greenart7c3.citrine.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue

private val ENTRY_DELIMITER_REGEX = Regex("[\\s,;]+")

/** Outcome of adding one or more delimiter-separated entries to an [EditableSet]. */
data class BatchAddResult(
    val added: Int,
    val duplicates: Int,
    val invalid: Int,
) {
    val hasAnyValid: Boolean
        get() = added > 0 || duplicates > 0
}

/** A set a settings screen edits, with the field new entries are typed or pasted in; [parse] turns each token into an entry, or null when invalid. */
class EditableSet<T>(initial: Set<T>, private val parse: (String) -> T?) {
    var values by mutableStateOf(initial)
        private set
    var input by mutableStateOf(TextFieldValue(""))

    /** Parses every delimiter-separated token in [input], adds all valid ones, and keeps only invalid tokens when mixed. */
    fun add(): BatchAddResult {
        val tokens = splitTokens(input.text)
        if (tokens.isEmpty()) return BatchAddResult(added = 0, duplicates = 0, invalid = 0)

        val validEntries = linkedSetOf<T>()
        val invalidTokens = mutableListOf<String>()
        var duplicates = 0

        for (token in tokens) {
            val parsed = parse(token)
            if (parsed == null) {
                invalidTokens.add(token)
            } else if (parsed in values || !validEntries.add(parsed)) {
                duplicates++
            }
        }

        if (validEntries.isNotEmpty()) {
            values = values + validEntries
        }
        val hasAnyValid = validEntries.isNotEmpty() || duplicates > 0
        if (hasAnyValid) {
            input = TextFieldValue(invalidTokens.joinToString("\n"))
        }
        return BatchAddResult(
            added = validEntries.size,
            duplicates = duplicates,
            invalid = invalidTokens.size,
        )
    }

    /** Puts the pasted [text] in the field and adds all valid entries from it. */
    fun paste(text: String): BatchAddResult {
        input = TextFieldValue(text)
        return add()
    }

    fun addAll(entries: Set<T>) {
        values = values + entries
    }

    fun remove(entry: T) {
        values = values - entry
    }

    fun reset(defaults: Set<T>) {
        values = defaults
    }

    private fun splitTokens(raw: String): List<String> {
        val trimmed = raw.trim()
        val unwrapped = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
        if (unwrapped.isEmpty()) return emptyList()
        return unwrapped
            .split(ENTRY_DELIMITER_REGEX)
            .filter { it.isNotBlank() }
    }
}
