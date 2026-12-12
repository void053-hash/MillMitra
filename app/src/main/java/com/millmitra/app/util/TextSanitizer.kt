package com.millmitra.app.util

/**
 * Utility to sanitize AI outputs, stripping raw markdown asterisks, hashes,
 * and normalizing bullet points into clean, high-contrast industrial text.
 */
object TextSanitizer {

    data class ParsedReport(
        val reportText: String,
        val vocabText: String?,
        val heardText: String? = null
    )

    fun splitReportAndVocab(rawText: String?): ParsedReport {
        if (rawText.isNullOrBlank()) return ParsedReport("", null, null)

        var working = rawText.trim()
        var heardText: String? = null

        // Extract optional [HEARD] ... [REPORT] section for multimodal voice notes
        val heardMatch = Regex("(?is)\\[heard\\]\\s*(.*?)\\s*\\[report\\]").find(working)
        if (heardMatch != null) {
            heardText = sanitizeForDisplay(heardMatch.groupValues[1])
            working = working.substring(heardMatch.range.last + 1).trim()
        } else {
            // Also strip standalone [REPORT] header if present
            working = working.replace(Regex("(?im)^\\[report\\]\\s*"), "").trim()
        }

        val parts = working.split(Regex("(?i)\\[vocab\\]"))
        val reportText = sanitizeForDisplay(parts[0])
        val vocabText = if (parts.size > 1 && parts[1].isNotBlank()) {
            sanitizeForDisplay(parts[1])
        } else null

        return ParsedReport(reportText, vocabText, heardText)
    }

    fun sanitizeForDisplay(rawText: String?): String {
        if (rawText.isNullOrBlank()) return ""

        return rawText
            // Replace markdown list bullets (* or - at start of line) with standard bullet symbol (•)
            .replace(Regex("(?m)^\\s*[*\\-]\\s+"), "• ")
            // Clean markdown bold (**text**) -> text
            .replace(Regex("\\*\\*(.*?)\\*\\*")) { it.groupValues[1] }
            // Clean markdown italics (*text*) -> text
            .replace(Regex("\\*(.*?)\\*")) { it.groupValues[1] }
            // Clean markdown headers (# Header) -> Header
            .replace(Regex("(?m)^#+\\s*"), "")
            // Clean backticks
            .replace("`", "")
            // Normalize excessive blank lines (more than 2 newlines -> 2 newlines)
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }
}
