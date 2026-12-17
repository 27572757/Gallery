@file:Suppress("MagicNumber")

package org.fossify.gallery.smartsearch

/**
 * Turns a Hebrew (or English) search phrase into several English prompts for
 * the on-device image/text model, whose text encoder is strongest in English.
 * The embeddings of the prompts are averaged by the caller.
 *
 * Examples:
 *  - "משפחה עומדת בחתונה" -> "a family standing at a wedding", ...
 *  - "משפחה על החוף"      -> "a family on the beach", ...
 *  - "נוף ים"             -> "sea landscape", "ocean view", ...
 *  - "בעלי חיים"           -> "animals", ...
 */
object HebrewQueryExpander {

    // Multi-word phrases first (matched longest-first).
    private val phrases = linkedMapOf(
        "בעלי חיים" to "animals",
        "בעל חיים" to "an animal",
        "נוף ים" to "sea landscape ocean view",
        "חוף ים" to "beach seashore",
        "על החוף" to "on the beach",
        "בחוף הים" to "on the beach",
        "יום הולדת" to "birthday party",
        "בר מצווה" to "bar mitzvah celebration",
        "בת מצווה" to "bat mitzvah celebration",
        "ברית מילה" to "brit milah ceremony",
        "חופה וקידושין" to "jewish wedding ceremony",
        "שולחן שבת" to "shabbat table",
        "נרות שבת" to "shabbat candles",
        "סעודת שבת" to "shabbat meal",
        "ארוחת ערב" to "dinner meal",
        "ארוחת בוקר" to "breakfast",
        "בית כנסת" to "synagogue",
        "כותל מערבי" to "western wall jerusalem",
        "הכותל" to "western wall jerusalem",
        "ירושלים העתיקה" to "old city of jerusalem",
        "ים המלח" to "dead sea",
        "הר מירון" to "mount meron",
        "קבר רחל" to "rachel tomb",
        "מערת המכפלה" to "cave of the patriarchs hebron",
        "גן חיות" to "zoo",
        "גן שעשועים" to "playground",
        "בריכת שחייה" to "swimming pool",
        "מגרש משחקים" to "playground",
        "כדור רגל" to "soccer football",
        "כדורגל" to "soccer football",
        "רכבת ישראל" to "train",
        "שדה תעופה" to "airport",
        "תחנת אוטובוס" to "bus station",
        "מרכז קניות" to "shopping mall",
        "בית חולים" to "hospital",
        "בית ספר" to "school",
        "גן ילדים" to "kindergarten",
        "תמונה משפחתית" to "family portrait",
        "צילום משפחתי" to "family portrait",
        "כל המשפחה" to "the whole family",
        "ילדים משחקים" to "children playing",
        "תינוק ישן" to "sleeping baby",
        "שקיעה בים" to "sunset over the sea",
        "זריחה" to "sunrise",
        "שלג" to "snow",
        "גשם" to "rain",
        "פרחים" to "flowers",
        "עצים" to "trees",
        "הרים" to "mountains",
        "מדבר" to "desert",
        "יער" to "forest",
        "אגם" to "lake",
        "נהר" to "river",
        "מפל" to "waterfall",
        "חיות מחמד" to "pets",
        "ציפורים" to "birds",
        "דגים" to "fish",
        "סוסים" to "horses",
        "כלבים" to "dogs",
        "חתולים" to "cats",
        "פרות" to "cows",
        "כבשים" to "sheep",
        "עיזים" to "goats",
        "תרנגולות" to "chickens",
        "ברווזים" to "ducks",
        "פרפרים" to "butterflies"
    )

    private val words = linkedMapOf(
        // people & family
        "משפחה" to "family", "משפחתי" to "family", "משפחתית" to "family",
        "אבא" to "father dad", "אמא" to "mother mom", "הורים" to "parents",
        "ילד" to "child boy", "ילדה" to "girl", "ילדים" to "children kids",
        "ילדות" to "girls", "תינוק" to "baby", "תינוקת" to "baby girl",
        "תינוקות" to "babies", "בן" to "son boy", "בת" to "daughter girl",
        "בנים" to "boys sons", "בנות" to "girls daughters",
        "אח" to "brother", "אחות" to "sister", "אחים" to "brothers siblings",
        "סבא" to "grandfather", "סבתא" to "grandmother", "סבים" to "grandparents",
        "חתן" to "groom", "כלה" to "bride", "זוג" to "couple",
        "איש" to "man", "אישה" to "woman", "אנשים" to "people",
        "גבר" to "man", "נשים" to "women", "גברים" to "men",
        "חברים" to "friends", "חבר" to "friend", "חברה" to "friend",
        "רב" to "rabbi", "חסיד" to "hasidic man", "חסידים" to "hasidic men",
        "חרדי" to "ultra orthodox jewish man", "חרדים" to "ultra orthodox jewish men",
        "דתי" to "religious jewish", "יהודי" to "jewish", "יהודים" to "jewish people",
        // events
        "חתונה" to "wedding", "חופה" to "wedding canopy ceremony",
        "אירוסין" to "engagement", "שמחה" to "celebration party",
        "מסיבה" to "party", "חגיגה" to "celebration", "חג" to "holiday festival",
        "שבת" to "shabbat", "סוכות" to "sukkot sukkah", "סוכה" to "sukkah",
        "פסח" to "passover seder", "חנוכה" to "hanukkah menorah candles",
        "פורים" to "purim costumes", "לג בעומר" to "lag baomer bonfire",
        "מדורה" to "bonfire", "הילולה" to "hillula celebration",
        "סיום" to "celebration ceremony", "טקס" to "ceremony",
        "הופעה" to "performance concert", "ריקודים" to "dancing",
        "רוקדים" to "dancing", "שרים" to "singing", "נגינה" to "music playing",
        "תזמורת" to "orchestra band", "זמר" to "singer",
        // places & nature
        "ים" to "sea ocean", "חוף" to "beach", "חול" to "sand",
        "גלים" to "waves", "מים" to "water", "בריכה" to "pool",
        "נוף" to "landscape view scenery", "טבע" to "nature",
        "הר" to "mountain", "גבעה" to "hill", "עמק" to "valley",
        "שדה" to "field", "פרח" to "flower", "עץ" to "tree",
        "דשא" to "grass lawn", "גן" to "garden park", "פארק" to "park",
        "רחוב" to "street", "עיר" to "city", "כפר" to "village",
        "בניין" to "building", "בית" to "house home", "דירה" to "apartment",
        "מטבח" to "kitchen", "סלון" to "living room", "חדר" to "room",
        "מרפסת" to "balcony", "גג" to "roof", "חצר" to "yard courtyard",
        "שוק" to "market", "חנות" to "store shop", "מסעדה" to "restaurant",
        "מלון" to "hotel", "צימר" to "cabin guesthouse",
        "ירושלים" to "jerusalem", "תל אביב" to "tel aviv",
        "צפת" to "safed", "טבריה" to "tiberias sea of galilee",
        "כנרת" to "sea of galilee lake", "אילת" to "eilat",
        "חיפה" to "haifa", "בני ברק" to "bnei brak",
        "אומן" to "uman ukraine", "קבר" to "tomb grave",
        "ציון" to "tomb shrine", "מצבה" to "gravestone",
        // animals
        "חיה" to "animal", "חיות" to "animals", "כלב" to "dog",
        "חתול" to "cat", "סוס" to "horse", "פרה" to "cow",
        "כבש" to "sheep lamb", "עז" to "goat", "תרנגול" to "rooster chicken",
        "ברווז" to "duck", "ציפור" to "bird", "יונה" to "dove pigeon",
        "דג" to "fish", "פרפר" to "butterfly", "דבורה" to "bee",
        "אריה" to "lion", "פיל" to "elephant", "גמל" to "camel",
        "חמור" to "donkey", "צבי" to "deer gazelle", "נחש" to "snake",
        // objects & food
        "אוכל" to "food", "עוגה" to "cake", "לחם" to "bread",
        "חלה" to "challah bread", "יין" to "wine", "קפה" to "coffee",
        "תה" to "tea", "פירות" to "fruits", "ירקות" to "vegetables",
        "ספר" to "book", "ספרים" to "books", "תורה" to "torah scroll",
        "סידור" to "prayer book", "גמרא" to "talmud book",
        "רכב" to "car", "מכונית" to "car", "אוטובוס" to "bus",
        "אופניים" to "bicycle", "מטוס" to "airplane", "סירה" to "boat",
        "אונייה" to "ship", "רכבת" to "train",
        "שולחן" to "table", "כיסא" to "chair", "מיטה" to "bed",
        "בגד" to "clothing", "בגדים" to "clothes", "שמלה" to "dress",
        "חליפה" to "suit", "כובע" to "hat", "שטריימל" to "shtreimel fur hat",
        "טלית" to "tallit prayer shawl", "תפילין" to "tefillin phylacteries",
        "כיפה" to "kippah yarmulke", "ציצית" to "tzitzit",
        "נרות" to "candles", "חנוכייה" to "menorah hanukkiah",
        "מתנה" to "gift present", "בלונים" to "balloons",
        "צעצוע" to "toy", "כדור" to "ball", "בובה" to "doll",
        "מחשב" to "computer", "טלפון" to "phone", "מצלמה" to "camera",
        "מסמך" to "document paper", "מכתב" to "letter",
        "צילום מסך" to "screenshot", "מסך" to "screen",
        // actions & descriptions
        "עומד" to "standing", "עומדת" to "standing", "עומדים" to "standing",
        "יושב" to "sitting", "יושבת" to "sitting", "יושבים" to "sitting",
        "הולך" to "walking", "הולכים" to "walking", "רץ" to "running",
        "משחק" to "playing", "משחקים" to "playing",
        "אוכלים" to "eating", "שותה" to "drinking",
        "מחייך" to "smiling", "מחייכים" to "smiling", "צוחק" to "laughing",
        "בוכה" to "crying", "קורא" to "reading", "לומד" to "studying learning",
        "מתפלל" to "praying", "מתפללים" to "praying",
        "שוחה" to "swimming", "שוחים" to "swimming",
        "חגיגי" to "festive elegant", "חגיגית" to "festive elegant",
        "חגיגיים" to "festive elegant", "יפה" to "beautiful",
        "גדול" to "big large", "קטן" to "small", "חדש" to "new",
        "ישן" to "old", "לבן" to "white", "שחור" to "black",
        "אדום" to "red", "כחול" to "blue", "ירוק" to "green",
        "צהוב" to "yellow", "ורוד" to "pink", "זהב" to "golden",
        "לילה" to "night", "בוקר" to "morning", "ערב" to "evening",
        "שמש" to "sun sunny", "ירח" to "moon", "שמיים" to "sky",
        "עננים" to "clouds", "אש" to "fire flames",
        "קבוצה" to "group of people", "קהל" to "crowd",
        "תמונה" to "photo", "צילום" to "photo picture",
        "דיוקן" to "portrait", "סלפי" to "selfie"
    )

    private val stopwords = setOf(
        "של", "את", "עם", "על", "אל", "מן", "מה", "זה", "זו", "זאת",
        "אני", "הוא", "היא", "הם", "הן", "יש", "אין", "כל", "גם",
        "או", "אבל", "כי", "אם", "לא", "כן", "מאוד", "יותר", "הכי",
        "תמונות", "תמונה", "חפש", "מצא", "תמצא", "בבקשה", "לי"
    )

    private val prefixes = listOf("וה", "וב", "ול", "ומ", "וש", "ה", "ב", "ל", "מ", "ו", "ש", "כ")

    fun expand(query: String): List<String> {
        val clean = query.trim().lowercase()
            .replace(Regex("[\\u0591-\\u05C7]"), "") // strip niqqud
            .replace(Regex("[\"'׳״.,!?;:()\\[\\]]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return emptyList()

        val hasHebrew = clean.any { it in '\u0590'..'\u05FF' }
        if (!hasHebrew) {
            return listOf(clean, "a photo of $clean").distinct()
        }

        var rest = " $clean "
        val translatedParts = ArrayList<String>()
        // phrases, longest first
        for ((he, en) in phrases.entries.sortedByDescending { it.key.length }) {
            if (rest.contains(" $he ") || rest.contains(" $he")) {
                translatedParts.add(en)
                rest = rest.replace(he, " ")
            }
        }
        val unknown = ArrayList<String>()
        for (raw in rest.trim().split(" ")) {
            val token = raw.trim()
            if (token.isEmpty() || token in stopwords) continue
            val hit = lookup(token)
            if (hit != null) {
                translatedParts.add(hit)
            } else if (token.any { it in 'a'..'z' }) {
                translatedParts.add(token)
            } else {
                unknown.add(token)
            }
        }

        val prompts = LinkedHashSet<String>()
        if (translatedParts.isNotEmpty()) {
            val joined = translatedParts.joinToString(" ")
            prompts.add(joined)
            prompts.add("a photo of $joined")
            // a couple of scene templates help compositional queries
            if (joined.contains("family")) {
                prompts.add("$joined together")
                prompts.add("family portrait $joined")
            }
            if (joined.contains("wedding")) prompts.add("people celebrating at a wedding $joined")
            if (joined.contains("beach")) prompts.add("people at the beach by the sea $joined")
            if (joined.contains("animals")) prompts.add("animals in nature $joined")
        }
        // NOTE: the raw Hebrew phrase is deliberately NOT added. Measured
        // locally, the English CLIP text encoder gives every Hebrew query
        // nearly the same high cosine (~0.24) regardless of content, which
        // would pollute the averaged prompt vector. The translated prompts
        // above carry the meaning.
        if (prompts.isEmpty() && unknown.isNotEmpty()) {
            // nothing translated: fall back to the raw query so the user
            // still gets a (weak) result instead of an error
            prompts.add(clean)
        }
        return prompts.take(6)
    }

    private fun lookup(token: String): String? {
        words[token]?.let { return it }
        phrases[token]?.let { return it }
        for (prefix in prefixes) {
            if (token.startsWith(prefix) && token.length > prefix.length + 1) {
                val stem = token.removePrefix(prefix)
                words[stem]?.let { return it }
                phrases[stem]?.let { return it }
            }
        }
        // plural / suffix fallbacks
        if (token.endsWith("ים") || token.endsWith("ות")) {
            words[token.dropLast(2)]?.let { return it }
        }
        if (token.endsWith("ה")) {
            words[token.dropLast(1)]?.let { return it }
        }
        return null
    }
}
