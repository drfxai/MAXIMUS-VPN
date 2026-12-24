package com.example.ui.vip

import java.util.Locale

/**
 * Which country a VIP server is in, for its map pin and its card. Pure code, shared with the tests.
 *
 * In order: the exit country this phone measured while connected through that server (the truth, remembered per
 * server by [com.example.vpn.subscription.VipExitMemory]); the country the profile itself carries; the aggregator's
 * "DE · " prefix; a flag emoji in the name; a capitalised two-letter code ("US", "UK"); then a country or a well-known
 * hosting city named in English, Persian or Russian ("Frankfurt", "آلمان", "Нью-Йорк"). A name like "VIP Trojan Fast"
 * has none of these and stays unknown until the first connection measures its exit.
 */
object VipCountry {

    fun resolve(name: String, profileCountry: String?, measuredExit: String? = null): String? {
        clean(measuredExit)?.let { return it }
        clean(profileCountry)?.let { return it }
        return fromName(name)
    }

    /** A known ISO code, upper case; "UK" becomes "GB". */
    fun clean(code: String?): String? {
        val c = code?.trim()?.uppercase(Locale.ROOT)?.let { if (it == "UK") "GB" else it } ?: return null
        return c.takeIf { it.length == 2 && VipGeo.anchor(it) != null }
    }

    fun fromName(name: String): String? {
        PREFIX.find(name)?.groupValues?.get(1)?.let { clean(it) }?.let { return it }
        flag(name)?.let { return it }
        CODE_TOKEN.findAll(name).forEach { m ->
            val token = m.groupValues[1]
            if (token !in AMBIGUOUS) clean(token)?.let { return it }
        }
        val lower = name.lowercase(Locale.ROOT)
        for ((country, words) in NAMES) {
            if (words.any { w -> contains(lower, w) }) return country
        }
        return null
    }

    /** The country of the first flag emoji (two regional-indicator letters) in [text]. */
    fun flag(text: String): String? {
        var i = 0
        var prev = -1
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp in 0x1F1E6..0x1F1FF) {
                if (prev >= 0) {
                    val code = String(charArrayOf('A' + (prev - 0x1F1E6), 'A' + (cp - 0x1F1E6)))
                    clean(code)?.let { return it }
                    prev = -1
                } else prev = cp
            } else prev = -1
            i += Character.charCount(cp)
        }
        return null
    }

    /** Whole-word match for Latin words; a plain substring for Persian and Russian (no reliable word breaks). */
    private fun contains(lower: String, word: String): Boolean {
        if (word.any { it.code > 0x7F }) return lower.contains(word)
        var from = 0
        while (true) {
            val at = lower.indexOf(word, from)
            if (at < 0) return false
            val before = if (at == 0) ' ' else lower[at - 1]
            val after = if (at + word.length >= lower.length) ' ' else lower[at + word.length]
            if (!before.isLetter() && !after.isLetter()) return true
            from = at + 1
        }
    }

    private val PREFIX = Regex("^([A-Z]{2}) \u00B7 ")
    private val CODE_TOKEN = Regex("(?<![A-Za-z])([A-Z]{2})(?![A-Za-z])")

    /** Two-letter capitals that are English words or protocol bits more often than countries. */
    private val AMBIGUOUS = setOf("IN", "IS", "IT", "NO", "ME", "AT", "BE", "TO", "AM", "AS", "DO", "GO", "OR", "SO", "MY", "AI", "ID", "PE", "TV", "CO", "WS")

    private val NAMES: List<Pair<String, List<String>>> = listOf(
        "US" to listOf("usa", "united states", "america", "new york", "los angeles", "san jose", "dallas", "miami", "chicago", "seattle",
            "ashburn", "virginia", "atlanta", "silicon valley", "san francisco", "آمریکا", "امریکا", "ایالات متحده", "сша", "америка", "нью-йорк"),
        "CA" to listOf("canada", "toronto", "montreal", "vancouver", "کانادا", "канада"),
        "GB" to listOf("united kingdom", "england", "london", "britain", "انگلیس", "انگلستان", "بریتانیا", "лондон", "великобритания", "англия"),
        "DE" to listOf("germany", "frankfurt", "berlin", "nuremberg", "falkenstein", "munich", "آلمان", "германия", "франкфурт"),
        "NL" to listOf("netherlands", "holland", "amsterdam", "rotterdam", "هلند", "нидерланды", "амстердам"),
        "FR" to listOf("france", "paris", "gravelines", "roubaix", "فرانسه", "франция", "париж"),
        "FI" to listOf("finland", "helsinki", "فنلاند", "финляндия", "хельсинки"),
        "SE" to listOf("sweden", "stockholm", "سوئد", "швеция", "стокгольм"),
        "NO" to listOf("norway", "oslo", "نروژ", "норвегия"),
        "DK" to listOf("denmark", "copenhagen", "دانمارک", "дания"),
        "PL" to listOf("poland", "warsaw", "لهستان", "польша", "варшава"),
        "CH" to listOf("switzerland", "zurich", "سوئیس", "швейцария"),
        "AT" to listOf("austria", "vienna", "اتریش", "австрия", "вена"),
        "IT" to listOf("italy", "milan", "rome", "ایتالیا", "италия", "милан"),
        "ES" to listOf("spain", "madrid", "اسپانیا", "испания", "мадрид"),
        "PT" to listOf("portugal", "lisbon", "پرتغال", "португалия"),
        "TR" to listOf("turkey", "türkiye", "istanbul", "ترکیه", "استانبول", "турция", "стамбул"),
        "AE" to listOf("emirates", "uae", "dubai", "امارات", "دبی", "оаэ", "дубай"),
        "RU" to listOf("russia", "moscow", "روسیه", "россия", "москва"),
        "UA" to listOf("ukraine", "kyiv", "اوکراین", "украина"),
        "AM" to listOf("armenia", "yerevan", "ارمنستان", "армения", "ереван"),
        "GE" to listOf("tbilisi", "گرجستان", "грузия"),
        "IR" to listOf("iran", "tehran", "ایران", "تهران", "иран"),
        "JP" to listOf("japan", "tokyo", "osaka", "ژاپن", "توکیو", "япония", "токио"),
        "KR" to listOf("korea", "seoul", "کره", "корея", "сеул"),
        "SG" to listOf("singapore", "سنگاپور", "сингапур"),
        "HK" to listOf("hong kong", "hongkong", "هنگ کنگ", "هنگ‌کنگ", "гонконг"),
        "IN" to listOf("india", "mumbai", "هند", "индия"),
        "AU" to listOf("australia", "sydney", "استرالیا", "австралия"),
        "BR" to listOf("brazil", "sao paulo", "são paulo", "برزیل", "бразилия"),
        "LT" to listOf("lithuania", "vilnius", "литва"),
        "LV" to listOf("latvia", "riga", "латвия"),
        "EE" to listOf("estonia", "tallinn", "эстония"),
        "CZ" to listOf("czech", "prague", "чехия"),
        "RO" to listOf("romania", "bucharest", "румыния"),
        "BG" to listOf("bulgaria", "sofia", "болгария"),
        "HU" to listOf("hungary", "budapest", "венгрия"),
        "IE" to listOf("ireland", "dublin", "ایرلند", "ирландия"),
        "KZ" to listOf("kazakhstan", "almaty", "قزاقستان", "казахстан")
    )
}
