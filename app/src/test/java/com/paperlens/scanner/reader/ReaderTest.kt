package com.paperlens.scanner.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTest {
    @Test fun bijoyWords() {
        val words = mapOf(
            "evsjv" to "বাংলা", "Avgvi" to "আমার", "evsjv‡`k" to "বাংলাদেশ", "wkÿv" to "শিক্ষা", "wk¶v" to "শিক্ষা",
            "ivóª" to "রাষ্ট্র", "¯^vaxbZv" to "স্বাধীনতা", "gš¿Yvjq" to "মন্ত্রণালয়", "cÖavbgš¿x" to "প্রধানমন্ত্রী",
            "wek¦we`¨vjq" to "বিশ্ববিদ্যালয়", "Kg©KZ©v" to "কর্মকর্তা", "cÖ‡qvRb" to "প্রয়োজন", "a‡g©" to "ধর্মে", "wbe©vPb" to "নির্বাচন",
            "MYcÖRvZš¿x evsjv‡`k miKvi" to "গণপ্রজাতন্ত্রী বাংলাদেশ সরকার", "†UwjwfkbÑ" to "টেলিভিশন-", "24" to "২৪",
        )
        fun canon(s: String) = s.replace("\u09AF\u09BC", "\u09DF").replace("\u09A1\u09BC", "\u09DC").replace("\u09A2\u09BC", "\u09DD")
        words.forEach { (bijoy, unicode) -> assertEquals(bijoy, canon(unicode), canon(Bijoy.toUnicode(bijoy))) }
    }

    @Test fun bijoyFonts() {
        assertTrue(Bijoy.isBijoyFont("SutonnyMJ"))
        assertTrue(Bijoy.isBijoyFont("ABCDEF+SutonnyMJ-Bold"))
        assertTrue(Bijoy.isBijoyFont("Kalpurush ANSI"))
        assertFalse(Bijoy.isBijoyFont("SutonnyOMJ"))
        assertFalse(Bijoy.isBijoyFont("Nirmala UI"))
        assertFalse(Bijoy.isBijoyFont("Arial"))
    }

    @Test fun numberFormats() {
        fun f(v: Double, c: String) = NumFmt.format(v, c, false)
        assertEquals("12,345.68", f(12345.678, "#,##0.00"))
        assertEquals("25.6%", f(0.256, "0.0%"))
        assertEquals("24/12/2026", f(46380.0, "dd/mm/yyyy"))
        assertEquals("25-Dec-26 6:00 PM", f(46381.75, "d-mmm-yy h:mm AM/PM"))
        assertEquals("14:05:09", f(0.5869097222, "hh:mm:ss"))
        assertEquals("(5.00)", f(-5.0, "0.00_);(0.00)"))
        assertEquals("৳ 1,200", f(1200.0, "[$৳-845] #,##0"))
        assertEquals("0.1", f(0.1, "General"))
        assertEquals("Tk 50 only", f(50.0, "\"Tk \"0\" only\""))
    }

    @Test fun csvQuotes() {
        assertEquals(listOf(listOf("a", "b,c"), listOf("say \"hi\"", "2")), TextReaders.parseCsv("a,\"b,c\"\n\"say \"\"hi\"\"\",2\n"))
    }

    @Test fun markupInTextIsEscaped() {
        assertTrue(TextReaders.plain("<script>x</script>").html.contains("&lt;script&gt;"))
    }

    @Test fun cutOffFilesGetAPlainMessage() {
        val f = java.io.File.createTempFile("cut", ".docx")
        try {
            f.writeBytes(byteArrayOf(0x50, 0x4B, 3, 4) + ByteArray(500))
            val e = runCatching { DocFormat.detect(f, "letter.docx") }.exceptionOrNull()
            assertTrue(e is ReadException && e.message!!.contains("damaged"))
        } finally { f.delete() }
    }
}
