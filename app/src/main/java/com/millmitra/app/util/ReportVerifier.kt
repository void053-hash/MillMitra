package com.millmitra.app.util

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigDecimal

/**
 * Deterministic Hybrid Report Verifier.
 * Combines Gemini's contextual spelling/grammar/equation extraction with exact Kotlin
 * BigDecimal & HH:MM duration arithmetic so math verification can never hallucinate.
 */
object ReportVerifier {

    data class MathVerificationLine(
        val label: String,
        val isCorrect: Boolean,
        val hindiText: String,
        val expectedValue: String? = null,
        val claimedValue: String? = null
    )

    data class VerifiedReportResult(
        val isAllGood: Boolean,
        val originalMessage: String,
        val correctedMessage: String,
        val mathLines: List<MathVerificationLine>,
        val textChangesHi: List<String>,
        val contextNotesHi: List<String>
    ) {
        val hasMathErrors: Boolean
            get() = mathLines.any { !it.isCorrect }

        val totalFixesCount: Int
            get() = mathLines.count { !it.isCorrect } + textChangesHi.size
    }

    /**
     * Parses Gemini's JSON response and runs exact local BigDecimal / HH:MM verification
     * on every extracted equation.
     */
    fun parseAndVerify(originalDraft: String, rawAiResponse: String): VerifiedReportResult {
        val cleanedJson = stripCodeFences(rawAiResponse)
        val root: JsonObject = try {
            JsonParser.parseString(cleanedJson).asJsonObject
        } catch (_: Exception) {
            // Graceful fallback if AI ever returned non-JSON plain text
            val fallbackCorrected = TextSanitizer.sanitizeForDisplay(rawAiResponse).ifBlank { originalDraft }
            val same = fallbackCorrected.trim() == originalDraft.trim()
            return VerifiedReportResult(
                isAllGood = same,
                originalMessage = originalDraft,
                correctedMessage = fallbackCorrected,
                mathLines = emptyList(),
                textChangesHi = if (same) emptyList() else listOf("टेक्स्ट सुधार किया गया है।"),
                contextNotesHi = emptyList()
            )
        }

        var corrected = root.get("corrected_message")
            ?.takeIf { !it.isJsonNull }
            ?.asString
            ?.trim()
            ?.ifBlank { originalDraft.trim() }
            ?: originalDraft.trim()

        val mathLines = mutableListOf<MathVerificationLine>()
        val mathArray = root.get("math_checks")?.takeIf { it.isJsonArray }?.asJsonArray
        if (mathArray != null) {
            for (elem in mathArray) {
                if (!elem.isJsonObject) continue
                val obj = elem.asJsonObject
                val label = obj.get("label")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty().ifBlank { "जोड़" }
                val op = obj.get("operator")?.takeIf { !it.isJsonNull }?.asString?.trim()?.lowercase().orEmpty()
                val unit = obj.get("unit")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                val claimedRaw = obj.get("claimed")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                val termsArray = obj.get("terms")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue

                val terms = termsArray.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString?.trim() }
                    .filter { it.isNotEmpty() }
                if (terms.size < 2 || claimedRaw.isEmpty()) continue

                if (op == "time_sum") {
                    verifyTimeSum(label, terms, claimedRaw, unit.ifBlank { "hr" })?.let { line ->
                        mathLines.add(line)
                        if (!line.isCorrect && line.expectedValue != null) {
                            corrected = safelyPatchClaimedValue(corrected, claimedRaw, line.expectedValue)
                        }
                    }
                } else {
                    verifyDecimalEquation(label, op.ifBlank { "sum" }, terms, claimedRaw, unit)?.let { line ->
                        mathLines.add(line)
                        if (!line.isCorrect && line.expectedValue != null) {
                            val expectedFormatted = matchScaleIfDecimal(claimedRaw, line.expectedValue)
                            corrected = safelyPatchClaimedValue(corrected, claimedRaw, expectedFormatted)
                        }
                    }
                }
            }
        }

        val textChanges = root.get("text_changes_hi")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString?.trim() }
            ?.filter { it.isNotBlank() }
            ?: emptyList()

        val contextNotes = root.get("context_notes_hi")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString?.trim() }
            ?.filter { it.isNotBlank() }
            ?: emptyList()

        val hasMathError = mathLines.any { !it.isCorrect }
        val isAllGood = !hasMathError && textChanges.isEmpty() && corrected.trim() == originalDraft.trim()

        return VerifiedReportResult(
            isAllGood = isAllGood,
            originalMessage = originalDraft.trim(),
            correctedMessage = corrected,
            mathLines = mathLines,
            textChangesHi = textChanges,
            contextNotesHi = contextNotes
        )
    }

    private fun verifyDecimalEquation(
        label: String,
        operator: String,
        termsRaw: List<String>,
        claimedRaw: String,
        unit: String
    ): MathVerificationLine? {
        val terms = termsRaw.mapNotNull { parseDecimalSafe(it) }
        val claimed = parseDecimalSafe(claimedRaw) ?: return null
        if (terms.size != termsRaw.size || terms.size < 2) return null

        val expected = when (operator) {
            "sub", "subtract", "diff" -> terms.drop(1).fold(terms.first()) { acc, v -> acc.subtract(v) }
            else -> terms.fold(BigDecimal.ZERO) { acc, v -> acc.add(v) }
        }

        val exprSymbol = if (operator == "sub" || operator == "subtract" || operator == "diff") " - " else " + "
        val exprStr = terms.joinToString(exprSymbol) { formatClean(it) }
        val expectedStr = formatClean(expected)
        val claimedStr = formatClean(claimed)
        val unitSuffix = if (unit.isNotBlank()) " $unit" else ""

        return if (expected.compareTo(claimed) == 0) {
            MathVerificationLine(
                label = label,
                isCorrect = true,
                hindiText = "$label: $exprStr = $expectedStr$unitSuffix ✓ (सही है)",
                expectedValue = expectedStr,
                claimedValue = claimedStr
            )
        } else {
            MathVerificationLine(
                label = label,
                isCorrect = false,
                hindiText = "$label: $exprStr = $expectedStr$unitSuffix होगा, न कि $claimedStr$unitSuffix",
                expectedValue = expectedStr,
                claimedValue = claimedStr
            )
        }
    }

    private fun verifyTimeSum(
        label: String,
        termsRaw: List<String>,
        claimedRaw: String,
        unit: String
    ): MathVerificationLine? {
        val minsList = termsRaw.mapNotNull { parseDurationMinutes(it) }
        val claimedMins = parseDurationMinutes(claimedRaw) ?: return null
        if (minsList.size != termsRaw.size || minsList.size < 2) return null

        val expectedMins = minsList.sum()
        val expectedStr = formatMinutes(expectedMins)
        val claimedStr = formatMinutes(claimedMins)
        val exprStr = minsList.joinToString(" + ") { formatMinutes(it) }

        return if (expectedMins == claimedMins) {
            MathVerificationLine(
                label = label,
                isCorrect = true,
                hindiText = "$label: $exprStr = $expectedStr $unit ✓ (सही है)",
                expectedValue = expectedStr,
                claimedValue = claimedStr
            )
        } else {
            MathVerificationLine(
                label = label,
                isCorrect = false,
                hindiText = "$label: $exprStr = $expectedStr $unit होगा, न कि $claimedStr $unit",
                expectedValue = expectedStr,
                claimedValue = claimedStr
            )
        }
    }

    private fun parseDecimalSafe(raw: String): BigDecimal? {
        val cleaned = raw.replace(",", "")
            .replace(Regex("[^0-9.\\-]"), "")
            .trim()
        return if (cleaned.isEmpty() || cleaned == "-" || cleaned == ".") null else {
            runCatching { BigDecimal(cleaned) }.getOrNull()
        }
    }

    private fun parseDurationMinutes(raw: String): Int? {
        val match = Regex("(\\d+)\\s*[:.]\\s*(\\d{1,2})").find(raw) ?: return null
        val h = match.groupValues[1].toIntOrNull() ?: return null
        val m = match.groupValues[2].toIntOrNull() ?: return null
        if (m >= 60) return null
        return h * 60 + m
    }

    private fun formatMinutes(totalMins: Int): String {
        val h = totalMins / 60
        val m = totalMins % 60
        return "$h:${m.toString().padStart(2, '0')}"
    }

    private fun formatClean(value: BigDecimal): String {
        val stripped = value.stripTrailingZeros()
        return if (stripped.compareTo(BigDecimal.ZERO) == 0) "0" else stripped.toPlainString()
    }

    private fun matchScaleIfDecimal(claimedRaw: String, expectedClean: String): String {
        val dotIndex = claimedRaw.indexOf('.')
        if (dotIndex < 0) return expectedClean
        val digitsAfterDot = claimedRaw.substring(dotIndex + 1).takeWhile { it.isDigit() }.length
        if (digitsAfterDot <= 0) return expectedClean
        return runCatching {
            BigDecimal(expectedClean).setScale(digitsAfterDot, java.math.RoundingMode.HALF_UP).toPlainString()
        }.getOrDefault(expectedClean)
    }

    private fun safelyPatchClaimedValue(text: String, claimedRaw: String, expectedFormatted: String): String {
        val cleanClaimed = claimedRaw.trim()
        if (cleanClaimed.isEmpty() || cleanClaimed == expectedFormatted) return text

        // 1. Exact token match first (handles durations like "1:25" cleanly)
        val exactPattern = Regex("(?<![0-9.])${Regex.escape(cleanClaimed)}(?![0-9.])")
        if (exactPattern.findAll(text).count() == 1) {
            return text.replace(exactPattern, expectedFormatted)
        }

        // 2. Trailing-zero-tolerant numeric match (e.g. claimed "198.0" from JSON matches "198.000" in message!)
        val claimedDec = parseDecimalSafe(cleanClaimed) ?: return text
        val expectedDec = parseDecimalSafe(expectedFormatted) ?: return text
        if (claimedDec.compareTo(expectedDec) == 0) return text

        val integerPart = claimedDec.stripTrailingZeros().toPlainString().substringBefore('.')
        val numericPattern = Regex("(?<![0-9.])${Regex.escape(integerPart)}(\\.0+)?(?![0-9.])")
        val matches = numericPattern.findAll(text).filter { m ->
            parseDecimalSafe(m.value)?.compareTo(claimedDec) == 0
        }.toList()

        if (matches.size == 1) {
            val matchedText = matches.first().value
            val patched = matchScaleIfDecimal(matchedText, formatClean(expectedDec))
            return text.replaceRange(matches.first().range, patched)
        }

        // Handle non-integer claimed decimals with varying trailing zeros (e.g. "198.5" vs "198.500")
        val generalNumberRegex = Regex("(?<![0-9.])-?\\d+(?:\\.\\d+)?(?![0-9.])")
        val generalMatches = generalNumberRegex.findAll(text).filter { m ->
            parseDecimalSafe(m.value)?.compareTo(claimedDec) == 0
        }.toList()
        return if (generalMatches.size == 1) {
            val matchedText = generalMatches.first().value
            val patched = matchScaleIfDecimal(matchedText, formatClean(expectedDec))
            text.replaceRange(generalMatches.first().range, patched)
        } else {
            text
        }
    }

    private fun stripCodeFences(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("```")) {
            trimmed
                .replace(Regex("^```[a-zA-Z]*\\s*"), "")
                .replace(Regex("\\s*```$"), "")
                .trim()
        } else {
            trimmed
        }
    }
}
