package com.paperlens.scanner.reader

/**
 * Bangla typed with Bijoy fonts (SutonnyMJ, Kalpurush ANSI…) is stored as Latin letters: "evsjv" means "বাংলা".
 * Those fonts aren't on the phone, so the text has to be turned into real Unicode Bangla to be readable.
 */
object Bijoy {
    private val fontName = Regex("(MJ|ANSI|SutonnyC|SutonnyE)( ?(Bold|Italic|Regular))*$", RegexOption.IGNORE_CASE)

    fun isBijoyFont(name: String?): Boolean {
        val n = name?.substringAfter('+')?.replace('-', ' ')?.replace(',', ' ')?.trim() ?: return false
        return fontName.containsMatchIn(n) && !n.contains("OMJ", ignoreCase = true)
    }

    private const val H = "\u09CD" // hasanta
    private const val REPH = '\uE000'

    // Half letters end with a hasanta and joined letters start with one, so pairs combine by themselves.
    private val map: Map<Char, String> = buildMap {
        fun put(from: String, vararg to: String) = from.forEachIndexed { i, c -> put(c, to[i]) }
        put("ABCDEFGHIJ", "অ", "ই", "ঈ", "উ", "ঊ", "ঋ", "এ", "ঐ", "ও", "ঔ")
        put("KLMNOPQRST", "ক", "খ", "গ", "ঘ", "ঙ", "চ", "ছ", "জ", "ঝ", "ঞ")
        put("UVWXYZ_`ab", "ট", "ঠ", "ড", "ঢ", "ণ", "ত", "থ", "দ", "ধ", "ন")
        put("cdefghijklmn", "প", "ফ", "ব", "ভ", "ম", "য", "র", "ল", "শ", "ষ", "স", "হ")
        put("opqrstu", "\u09DC", "\u09DD", "\u09DF", "ৎ", "ং", "ঃ", "ঁ")
        put("vwxyz~", "া", "ি", "ী", "ু", "ু", "ূ")
        put("0123456789", "০", "১", "২", "৩", "৪", "৫", "৬", "৭", "৮", "৯")
        put("|ÒÓÔÕ", "।", "“", "”", "‘", "’")
        // vowel sign variants
        put("“æƒ‚„…†‡ˆ‰Š", "ু", "ু", "ূ", "ূ", "ৃ", "ৃ", "ে", "ে", "ৈ", "ৈ", "ৗ")
        // second halves
        put("¨ª«Ö", H + "য", H + "র", H + "র", H + "র")
        put("^¡¦Ÿ", H + "ব", H + "ব", H + "ব", H + "ব")
        put("¥§¢£", H + "ম", H + "ম", H + "ভ", H + "ভ" + H + "র")
        put("\u00AD¬øœèú", H + "ল", H + "ল", H + "ল", H + "ন", H + "ণ", H + "প")
        put("‹Œ—Í", H + "ক", H + "ক" + H + "র", H + "ত", H + "ত")
        put("$&\\–Ð", "৳", H, "॥", "ু", "-")
        put("’‘¿", H + "থ", H + "তু", H + "ত" + H + "র")
        // first halves
        put("š›˜™", "ন" + H, "ন" + H, "দ" + H, "দ" + H)
        put("¤¯®”•", "ম" + H, "স" + H, "ষ" + H, "চ" + H, "ঙ" + H)
        // whole joined letters
        put("°±²³´µ¶ÿ·", "ক্ক", "ক্ট", "ক্ষ্ম", "ক্ত", "ক্ম", "ক্র", "ক্ষ", "ক্ষ", "ক্স")
        put("¸¹º»¼½¾À", "গু", "গ্গ", "গ্দ", "গ্ধ", "ঙ্ক", "ঙ্গ", "জ্জ", "জ্ঝ")
        put("ÁÂÃÄÅÆÇ", "জ্ঞ", "ঞ্চ", "ঞ্ছ", "ঞ্জ", "ঞ্ঝ", "ট্ট", "ড্ড")
        put("ÈÉÊËÌÎÏ", "ণ্ট", "ণ্ঠ", "ণ্ড", "ত্ত", "ত্থ", "ত্র", "দ্দ")
        put("×ØÙÚÛÜÝ", "দ্ধ", "দ্ব", "দ্ম", "ন্ঠ", "ন্ড", "ন্ধ", "ন্স")
        put("ÞßàáâãäåÑ", "প্ট", "প্ত", "প্প", "প্স", "ব্জ", "ব্দ", "ব্ধ", "ভ্র", "-")
        put("çéêëìíî", "ম্ফ", "ল্ক", "ল্গ", "ল্ট", "ল্ড", "ল্প", "ল্ফ")
        put("ïðñòóôõ", "শু", "শ্চ", "শ্ছ", "ষ্ণ", "ষ্ট", "ষ্ঠ", "ষ্ফ")
        put("ö÷ùûüýþ", "স্খ", "স্ট", "স্ফ", "হু", "হৃ", "হ্ন", "হ্ম")
        put('©', REPH.toString())
    }

    private const val C = "[\u0995-\u09B9\u09DC-\u09DF\u09CE]"
    private const val CLUSTER = "(?:$C$H)*$C"
    private val rephAfter = Regex("($CLUSTER)([\u09BE-\u09CC\u09D7]*)$REPH")
    private val vowelBefore = Regex("([\u09BF\u09C7\u09C8])($CLUSTER)")
    private val doubleHasanta = Regex("$H{2,}")

    /** For formats that don't say which font a text uses: Bijoy text has signs that normal writing doesn't. */
    fun looksBijoy(s: String): Boolean = s.none { it in '\u0980'..'\u09FF' } && s.any { it in "‡†©¨ªš¿Ö¯®Íƒ„¶ÿ¤›" }

    fun toUnicode(s: String): String {
        val sb = StringBuilder(s.length * 2)
        s.forEachIndexed { i, c ->
            val prev = s.getOrNull(i - 1)
            sb.append(
                when {
                    // These two stand for different letters depending on what they follow.
                    c == 'Í' && prev != '¯' && prev != 'š' -> "ত্ম"
                    c == 'æ' && prev != 'i' -> "ম্ন"
                    else -> map[c] ?: c.toString()
                },
            )
        }
        return sb.toString()
            .replace(doubleHasanta, H)
            .replace(rephAfter, "র$H$1$2")   // reph is typed after its letter
            .replace(REPH.toString(), "র$H")
            .replace(vowelBefore, "$2$1")    // ি ে ৈ are typed before their letter
            .replace("\u09C7\u09BE", "\u09CB")
            .replace("\u09C7\u09D7", "\u09CC")
            .replace("অা", "আ")
    }
}
