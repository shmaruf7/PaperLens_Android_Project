package com.paperlens.scanner.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedNameTest {
    @Test fun keepsGoodNames() {
        assertNull(correctedName("new test.pdf", "pdf"))
        assertNull(correctedName("SCAN.PDF", "pdf"))
        assertNull(correctedName("দলিল (1).docx", "docx"))
    }

    @Test fun repairsMissingOrReplacedEndings() {
        assertEquals("new test.pdf", correctedName("new test", "pdf"))
        assertEquals("new test.docx", correctedName("new test.bin", "docx"))
        assertEquals("new test.pdf", correctedName("new test.pdf.bin", "pdf"))
        assertEquals("Report v1.2.pdf", correctedName("Report v1.2", "pdf"))
        assertEquals("দলিল.docx", correctedName("দলিল.bin", "docx"))
        assertEquals("notes.kt", correctedName("notes.kt.txt", "kt"))
    }
}