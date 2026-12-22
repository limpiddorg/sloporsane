package org.limpidd.sos.mobile

import androidx.compose.runtime.Composable

internal data class EditFile(val label: String, val description: String, val patch: String)

internal fun Record.isBatchEdit() = "oldString" !in this || "edits" in this

// Only the daemon's preview or recorded result can supply a diff. The call's
// lightweight paths are also available while pending and after a refusal.
internal fun editFiles(arguments: Record, metadata: Record = emptyRecord, proposed: Boolean = false): List<EditFile> {
    val recorded = metadata.items(if (proposed) "proposedFiles" else "files")
    val files = recorded.ifEmpty { arguments.items("files") }
    if (files.isEmpty()) return arguments.words("filePaths").map { EditFile(it, it, "") }
    return files.map { file ->
        val source = file.str("filePath").ifEmpty { file.str("filepath") }
        val destination = file.str("movePath").ifEmpty { source }
        val path = if (destination == source) source else "$source → $destination"
        val label = file.str("relativePath").ifEmpty { destination }
        val description = listOf(file.kind, path).filter(String::isNotEmpty).joinToString(" · ")
        EditFile(label, description, if (recorded.isEmpty()) "" else file.str("patch"))
    }
}

@Composable
internal fun EditPreview(files: List<EditFile>) {
    files.forEach { file ->
        if (file.patch.isEmpty()) Muted(file.description)
        else Folding(file.description, compact = true) { CodeBlock(file.patch, diff = true) }
    }
}

internal fun rangedRead(arguments: Record, result: Record) = !result.flag("isError") &&
    ("ranges" in arguments || "sections" in result.obj("metadata").obj("display"))

private val grepHeader = Regex("^\\[(.+)#[A-F0-9]{32}\\]$", RegexOption.MULTILINE)
internal fun grepOutput(output: String) = grepHeader.replace(output, "$1:")

@Composable
internal fun ReadSections(result: Record) {
    val display = result.obj("metadata").obj("display")
    for (section in display.items("sections")) {
        val label = "Lines ${section.str("lineStart")}–${section.str("lineEnd")} · ${display.str("totalLines")} total"
        val text = section.str("text")
        if (text.isEmpty()) Muted(label) else CodeBlock(text, label)
    }
    if (display.flag("truncated")) Muted("Output truncated")
}
