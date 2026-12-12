package com.millmitra.app

import com.millmitra.app.util.MillOfflineTranslator
import com.millmitra.app.util.TextSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSanitizerTest {

    @Test
    fun `splitReportAndVocab parses heard report and vocab sections`() {
        val raw = """
            [HEARD]
            आज 2 बजे काउच रोल में दिक्कत आई थी, 45 मिनट डाउनटाइम रहा।
            [REPORT]
            • **Couch roll** issue occurred at 2:00 PM causing 45 minutes downtime.
            * Bearing was replaced and machine resumed.
            [VOCAB]
            • resumed: फिर से शुरू हुआ
        """.trimIndent()

        val parsed = TextSanitizer.splitReportAndVocab(raw)

        assertEquals(
            "आज 2 बजे काउच रोल में दिक्कत आई थी, 45 मिनट डाउनटाइम रहा।",
            parsed.heardText
        )
        assertTrue(parsed.reportText.contains("Couch roll issue occurred at 2:00 PM"))
        assertTrue(parsed.reportText.contains("• Bearing was replaced and machine resumed."))
        assertTrue(!parsed.reportText.contains("**"))
        assertEquals("• resumed: फिर से शुरू हुआ", parsed.vocabText)
    }

    @Test
    fun `splitReportAndVocab handles plain decode response without heard section`() {
        val raw = "पेपर मशीन पर पेपर टूट रहा है।"
        val parsed = TextSanitizer.splitReportAndVocab(raw)

        assertNull(parsed.heardText)
        assertEquals("पेपर मशीन पर पेपर टूट रहा है।", parsed.reportText)
        assertNull(parsed.vocabText)
    }

    @Test
    fun `offline decode outputs pure devanagari mill terminology`() {
        val out = MillOfflineTranslator.decodeEnglishToHindiOffline("Paper break on machine")
        assertTrue(out.contains("पेपर"))
        assertTrue(out.contains("मशीन"))
    }
}
