package com.millmitra.app

import com.millmitra.app.util.ReportVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportVerifierTest {

    @Test
    fun `detects wrong 3-shift sum and patches corrected message deterministically`() {
        val draft = """
            Shift A - 56.000 ton
            Shift B - 66.000 ton
            Shift C - 78.000 ton
            M/c production: 198.000 ton
            0:30hr prod loss for steam pressure daun
        """.trimIndent()

        // Even if AI leaves 198.000 in corrected_message, local BigDecimal engine fixes it to 200.000!
        val aiJson = """
            ```json
            {
              "corrected_message": "Shift A - 56.000 ton\nShift B - 66.000 ton\nShift C - 78.000 ton\nM/c production: 198.000 ton\n0:30hr prod loss for steam pressure down",
              "math_checks": [
                {
                  "label": "3-Shift Production",
                  "operator": "sum",
                  "terms": ["56.000", "66.000", "78.000"],
                  "claimed": "198.000",
                  "unit": "ton"
                }
              ],
              "text_changes_hi": [
                "स्पेलिंग: \"daun\" → \"down\""
              ],
              "context_notes_hi": []
            }
            ```
        """.trimIndent()

        val result = ReportVerifier.parseAndVerify(draft, aiJson)

        assertFalse(result.isAllGood)
        assertTrue(result.hasMathErrors)
        assertEquals(2, result.totalFixesCount)
        assertTrue(result.correctedMessage.contains("200.000 ton"))
        assertFalse(result.correctedMessage.contains("198.000"))
        assertTrue(result.mathLines.first().hindiText.contains("56 + 66 + 78 = 200 ton होगा, न कि 198 ton"))
    }

    @Test
    fun `verifies downtime HH MM duration sum accurately`() {
        val draft = "Shift A 0:20hr, 0:30hr, Shift B 0:10hr, Shift C 0:10hr. Total downtime: 1:25hr"
        val aiJson = """
            {
              "corrected_message": "Shift A 0:20hr, 0:30hr, Shift B 0:10hr, Shift C 0:10hr. Total downtime: 1:25hr",
              "math_checks": [
                {
                  "label": "Total Downtime",
                  "operator": "time_sum",
                  "terms": ["0:20", "0:30", "0:10", "0:10"],
                  "claimed": "1:25",
                  "unit": "hr"
                }
              ],
              "text_changes_hi": [],
              "context_notes_hi": []
            }
        """.trimIndent()

        val result = ReportVerifier.parseAndVerify(draft, aiJson)

        assertTrue(result.hasMathErrors)
        assertTrue(result.correctedMessage.contains("1:10hr"))
        assertTrue(result.mathLines.first().hindiText.contains("1:10 hr होगा, न कि 1:25 hr"))
    }

    @Test
    fun `returns all good when math matches and no text changes needed`() {
        val draft = "Shift A - 56.000 ton\nShift B - 66.000 ton\nShift C - 78.000 ton\nM/c production: 200.000 ton"
        val aiJson = """
            {
              "corrected_message": "Shift A - 56.000 ton\nShift B - 66.000 ton\nShift C - 78.000 ton\nM/c production: 200.000 ton",
              "math_checks": [
                {
                  "label": "3-Shift Production",
                  "operator": "sum",
                  "terms": ["56.000", "66.000", "78.000"],
                  "claimed": "200.000",
                  "unit": "ton"
                }
              ],
              "text_changes_hi": [],
              "context_notes_hi": []
            }
        """.trimIndent()

        val result = ReportVerifier.parseAndVerify(draft, aiJson)

        assertTrue(result.isAllGood)
        assertFalse(result.hasMathErrors)
        assertEquals(0, result.totalFixesCount)
        assertTrue(result.mathLines.first().hindiText.contains("सही है"))
    }

    @Test
    fun `patches 198_000 when AI returns numeric 198_0 without trailing zeros`() {
        val draft = "Shift A - 56.000 ton\nShift B - 66.000 ton\nShift C - 78.000 ton\nM/c production: 198.000 ton"
        val aiJson = """
            {
              "corrected_message": "Shift A - 56.000 ton\nShift B - 66.000 ton\nShift C - 78.000 ton\nM/c production: 198.000 ton",
              "math_checks": [
                {
                  "label": "M/c production",
                  "operator": "sum",
                  "terms": [56.0, 66.0, 78.0],
                  "claimed": 198.0,
                  "unit": "ton"
                }
              ],
              "text_changes_hi": [],
              "context_notes_hi": []
            }
        """.trimIndent()

        val result = ReportVerifier.parseAndVerify(draft, aiJson)

        assertTrue(result.hasMathErrors)
        assertTrue(result.correctedMessage.contains("200.000 ton"))
        assertFalse(result.correctedMessage.contains("198.000"))
    }
}
