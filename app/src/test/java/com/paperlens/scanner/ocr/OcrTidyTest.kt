package com.paperlens.scanner.ocr

import com.paperlens.scanner.data.OcrWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrTidyTest {
    @Test fun dottedLinesBecomeDots() {
        assertEquals("3.4 Frontend ..... 12", OcrEngine.tidyLeaders("3.4 Frontend ......,০০০০০০০০০০০০০০০০০ 12"))
        assertEquals("Phone 01700000000", OcrEngine.tidyLeaders("Phone 01700000000"))
        assertEquals("____________", OcrEngine.tidyLeaders("____________"))
    }

    @Test fun pageNumbersGoBackToTheirLines() {
        val lines = listOf(
            OcrWord("1.1 Introduction....", 10, 100, 300, 120), OcrWord("1.2 Objectives..", 10, 130, 300, 150), OcrWord("Page", 10, 900, 60, 920),
            OcrWord(".10", 800, 131, 830, 149), OcrWord("4", 810, 102, 820, 119), OcrWord("2026", 400, 500, 450, 520),
        )
        assertEquals("1.1 Introduction.... 4\n1.2 Objectives.. .10\nPage\n2026", OcrEngine.joinNumbers(lines))
    }

    @Test fun tellsEnglishPagesFromBanglaOnes() {
        assertTrue(OcrEngine.mostlyLatin("Chapter 1: Introduction ......,০০০০০০০০০০০০০০০", 0))
        assertFalse(OcrEngine.mostlyLatin("গণপ্রজাতন্ত্রী বাংলাদেশ সরকার Government of the People's Republic", 3))
        assertFalse(OcrEngine.mostlyLatin("A long English page with one line of Bangla on it: আমার সোনার", 2))
    }
}
