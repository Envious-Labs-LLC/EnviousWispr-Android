package com.envi.wispr.cleanup

/** Reference tables from macOS b60e49a3be1d (2026-12-25); one table per decision. */
internal object CleanupReferenceTables {
    private fun wordList(raw: String): List<String> =
        raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun wordSet(raw: String): Set<String> = wordList(raw).toSet()

    val countryCodeTLDs = setOf("de", "nl", "fr", "es", "pt", "pl", "se", "dk", "fi", "hu", "cz", "sk", "ru", "ua", "ch", "gr", "ie", "uk", "eu", "si", "hr", "lt", "lv", "ee", "bg", "ro")
    val englishProseDomainWords = setOf("the", "a", "an", "this", "that", "these", "those", "my", "your", "our", "his", "her", "its", "their", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten")
    val dottedNameRefusedSuffixes = setOf("js", "ts", "py", "rb", "go", "rs", "md", "txt", "html", "css", "json", "swift", "app", "pdf", "doc", "docx", "xls", "xlsx", "csv", "png", "jpg", "zip", "com", "net", "org", "io", "ai", "dev", "co")
    val nameRefusedSuffixes = dottedNameRefusedSuffixes + wordSet("ppt pptx jpeg gif mp3 mp4 mov dmg htm log exe pkg env local")
    val neutralNameRefusedWords = setOf("a", "al", "de", "del", "en", "para", "por", "con", "y", "o", "e", "u", "es", "la", "el", "los", "las", "un", "una", "à", "au", "aux", "du", "des", "pour", "par", "avec", "et", "ou", "le", "les", "une", "chez", "do", "na", "w", "z", "i", "dla", "od", "to", "jest", "ze", "we", "naar", "aan", "voor", "van", "met", "of", "het", "een", "op", "in", "bij", "is", "an", "zu", "für", "und", "oder", "der", "die", "das", "ein", "eine", "mit", "bei")
    val russianNameRefusedWords = setOf("на", "и", "в", "это", "к", "для")
    val portugueseNameRefusedWords = setOf("ao", "aos", "à", "que", "em", "o", "os", "é")
    val italianNameRefusedWords = setOf("ai", "alla", "allo", "alle", "il", "lo", "di", "della")
    val foreignDashWords = setOf("strich", "bindestrich", "tiret", "guion", "guión", "trattino", "traço", "hífen", "hifen")
    val englishDashWords = setOf("dash", "hyphen")
    val neutralOnlyDashWords = setOf("łącznik", "myślnik", "kreska", "streepje", "koppelteken", "koppel teken", "trait d'union", "дефис", "тире")
    val neutralDashWords: Set<String> = neutralOnlyDashWords + foreignDashWords + englishDashWords
    val neutralPlusWords = listOf("plus", "más", "mas", "più", "piu", "mais", "плюс", "plusz")
    val neutralUnderscoreWords = listOf(
        "underscore", "unterstrich", "guion bajo", "guión bajo", "barra baja", "sublinhado",
        "underline", "trattino basso", "tiret bas", "laag streepje", "подчёркивание", "подчеркивание",
        "podtržítko", "podčiarkovník", "podkreślnik", "podkreślenie", "understreck", "understreg",
        "understrek",
    )
    val dutchDashWords = setOf("streepje", "koppelteken", "koppel teken")
    val streetTypes = setOf("Road", "Street", "Avenue", "Lane", "Drive", "Boulevard", "Court", "Way", "Place", "Circle", "Terrace", "Parkway", "Trail", "Highway")
    val streetDirections = setOf("Northeast", "Northwest", "Southeast", "Southwest", "North", "South", "East", "West")
    val streetUnitWords = setOf("Apartment", "apartment", "Apt", "apt", "Suite", "suite", "Unit", "unit", "Room", "room", "Floor", "floor")
    val usStates = setOf("Alabama", "Alaska", "Arizona", "Arkansas", "California", "Colorado", "Connecticut", "Delaware", "Florida", "Georgia", "Hawaii", "Idaho", "Illinois", "Indiana", "Iowa", "Kansas", "Kentucky", "Louisiana", "Maine", "Maryland", "Massachusetts", "Michigan", "Minnesota", "Mississippi", "Missouri", "Montana", "Nebraska", "Nevada", "New Hampshire", "New Jersey", "New Mexico", "New York", "North Carolina", "North Dakota", "Ohio", "Oklahoma", "Oregon", "Pennsylvania", "Rhode Island", "South Carolina", "South Dakota", "Tennessee", "Texas", "Utah", "Vermont", "Virginia", "Washington", "West Virginia", "Wisconsin", "Wyoming", "District of Columbia")
    val usStateCodes = setOf("AL", "AK", "AZ", "AR", "CA", "CO", "CT", "DE", "FL", "GA", "HI", "ID", "IL", "IN", "IA", "KS", "KY", "LA", "ME", "MD", "MA", "MI", "MN", "MS", "MO", "MT", "NE", "NV", "NH", "NJ", "NM", "NY", "NC", "ND", "OH", "OK", "OR", "PA", "RI", "SC", "SD", "TN", "TX", "UT", "VT", "VA", "WA", "WV", "WI", "WY", "DC")
    val addressIntroducers = setOf("to", "at", "for", "is", "was", "are", "were", "be", "from", "on", "into", "onto", "via", "and", "or", "near", "of", "as", "address")
    val slashSubjectPronouns = setOf("i", "you", "he", "she", "it", "we", "they")
    val slashObjectPronouns = setOf("me", "you", "him", "her", "it", "us", "them")
    val slashPossessives = setOf("my", "your", "his", "her", "its", "our", "their", "mine", "yours", "hers", "ours", "theirs")
    val slashFunctionPairs = setOf("and/or", "or/and", "on/off", "off/on", "in/out", "out/in", "up/down", "down/up", "yes/no", "no/yes", "before/after", "after/before", "auto/off", "top/down", "bottom/up")
    val slashDeterminers = setOf("a", "an", "the", "this", "that", "these", "those", "another", "one", "any", "each", "every", "some", "all", "both", "either", "neither", "my", "your", "his", "her", "its", "our", "their")
    val slashModalsAndNegators = setOf("will", "would", "can", "could", "should", "must", "may", "might", "shall", "gonna", "wanna", "let's", "not", "never", "don't", "doesn't", "didn't", "won't", "wouldn't", "can't", "couldn't", "shouldn't", "cannot")
    val slashAuxiliaries = setOf("is", "are", "am", "was", "were", "be", "been", "being", "do", "does", "did", "have", "has", "had")
    val slashConjunctions = setOf("and", "or", "but", "so", "if")
    val slashPrepositions = setOf("with", "in", "on", "at", "for", "of", "by", "from", "into", "about", "via", "like", "as", "than", "between", "after", "before", "until", "under", "over", "through", "to")
    val slashDiscourse = setOf("okay", "ok", "alright", "yes", "yeah", "yep", "sure", "hey", "oh", "anyway", "cool", "great", "thanks")
    val slashParticles = setOf("off", "down")
    val slashParticleVerbs = setOf("kick", "kicked", "kicking", "fire", "fired", "firing")
    val slashDestinationWords = setOf("switch", "switched", "switching", "back", "over", "straight", "directly")
    val slashCommandNouns = setOf("command", "commands", "skill", "skills", "shortcut", "shortcuts")
    val slashIndefinites = setOf("everything", "something", "anything", "nothing", "everyone", "someone", "anyone", "everybody", "somebody", "anybody")
    val slashAdverbs = setOf("then", "just", "now", "also", "always", "simply", "first", "next", "please", "maybe", "probably", "perhaps", "usually", "often", "sometimes")
    val slashSubordinators = setOf("after", "before", "until", "when", "once", "while", "whenever")
    val slashCommandVerbs = setOf("use", "using", "used", "type", "typed", "typing", "run", "ran", "running", "try", "tried", "say", "said", "says", "hit", "send", "sent", "press", "pressed", "enter", "entered", "call", "called", "invoke", "invoked", "add", "added", "remember", "forget", "forgot", "forgetting", "document", "documented", "mention", "mentioned", "prefix", "replace", "replaced", "show", "showed", "shows", "see", "saw", "recommend", "suggest", "prefer", "need", "needs", "want", "wants", "know", "learn", "learned", "teach", "taught", "explain", "explained", "define", "defined", "insert", "put", "choose", "chose", "pick", "picked", "select", "selected", "execute", "executed", "write", "wrote", "means", "meaning", "launch", "launched", "trigger", "triggered", "fire", "fired", "kick", "kicked", "issue", "issued", "apply", "applied", "perform", "performed")
    val slashSchemes = setOf("http", "https", "ftp")
    val slashAbbreviations = setOf("mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "mt", "vs", "etc")
    val markerCountNouns = setOf("ad", "ads", "advert", "advertisement", "break", "burst", "centimeter", "centimeters", "clip", "cm", "commercial", "countdown", "cup", "cups", "day", "days", "degree", "degrees", "delay", "feet", "foot", "gallon", "gallons", "gap", "gram", "grams", "head", "inch", "inches", "interval", "intro", "introduction", "kg", "kilogram", "kilograms", "kilometer", "kilometers", "km", "lb", "lbs", "lead", "liter", "liters", "litre", "litres", "mark", "meter", "meters", "metre", "metres", "mg", "mile", "miles", "milligram", "milligrams", "milliliter", "milliliters", "millimeter", "millimeters", "ml", "mm", "month", "months", "mph", "ounce", "ounces", "oz", "pause", "percent", "pound", "pounds", "rest", "rule", "second", "seconds", "segment", "spot", "sprint", "tablespoon", "tablespoons", "tbsp", "teaser", "teaspoon", "teaspoons", "time", "timer", "times", "trailer", "tsp", "video", "week", "weeks", "window", "window.", "yard", "yards", "year", "years")

    val addressWordPairs = mapOf(
        "at" to setOf("dot", "punkt"),
        "klammeraffe" to setOf("punkt"),
        "affenschwanz" to setOf("punkt"),
        "arroba" to setOf("punto", "ponto"),
        "chiocciola" to setOf("punto"),
        "apenstaartje" to setOf("punt"),
        "apestaartje" to setOf("punt"),
        "malpa" to setOf("kropka"),
        "małpa" to setOf("kropka"),
        "sobaka" to setOf("точка"),
        "собака" to setOf("точка"),
        "сабака" to setOf("кропка"),
        "малпа" to setOf("кропка"),
        "собачка" to setOf("крапка", "точка"),
        "равлик" to setOf("крапка"),
        "zavináč" to setOf("tečka", "bodka"),
        "snabel-a" to setOf("punkt", "punktum"),
        "snabela" to setOf("punkt", "punktum"),
        "krøllalfa" to setOf("punktum", "prikk"),
        "kukac" to setOf("pont"),
        "arobase" to setOf("point"),
        "ät" to setOf("piste"),
        "miuku" to setOf("piste"),
        "miukumauku" to setOf("piste"),
        "kissanhäntä" to setOf("piste"),
    )

    val joinedAddressEndings: List<String> = wordList(
        """
        com org net io co dev me ai app edu gov uk de fr es it pl nl br pt eu ch at be ca au us in nz za
        jp cn kr mx ar se no dk fi cz ru ua info biz tech studio xyz company online shop store site
        website agency email cloud design group team live life world pro blog news media space digital
        solutions software systems services global health finance law academy education school church
        foundation gov int cat eus gal il tr th vn ph id my sg hk tw ae sa eg gr ro hu bg hr si sk ee
        lv lt is ie lu li mt cy rs by kz ge am az cl pe uy ec ve cr pa tv fm gg vc so sh gl la to im
        """,
    )

    val personalMailHosts: Set<String> = wordSet(
        """
        gmail.com googlemail.com yahoo.com yahoo.co.uk ymail.com hotmail.com hotmail.co.uk
        outlook.com live.com msn.com icloud.com me.com mac.com aol.com proton.me
        protonmail.com pm.me fastmail.com hey.com gmx.com gmx.de gmx.net web.de t-online.de
        mail.com zoho.com comcast.net verizon.net btinternet.com orange.fr wanadoo.fr
        laposte.net sfr.fr libero.it uol.com.br bol.com.br terra.com.br wp.pl o2.pl onet.pl
        interia.pl mail.ru yandex.ru qq.com 163.com naver.com rediffmail.com
        """,
    )

    val twoLabelEndings: Set<String> = wordSet(
        """
        co.uk org.uk ac.uk gov.uk com.au net.au org.au co.nz co.in com.br co.za com.mx com.ar
        co.jp com.sg com.pl co.il com.tr co.kr com.cn com.hk com.tw
        """,
    )

    val atWordsNeverNamingAWebsite: Set<String> = setOf(
        "arroba", "arobase", "chiocciola", "apenstaartje", "apestaartje",
        "собака", "собачка", "zavináč",
    )

    val spanishTalkWords: Set<String> = wordSet(
        """
        escribe escribes escribir pon poner falta usa usar añade añadir borra primero luego después
        símbolo signo tecla lleva tiene sin no mi tu su como sobre desde hasta se está dirección palabra
        escríbeme escribeme envía envia envíame enviame enviar manda mándame mandame
        """,
    )

    val portugueseTalkWords: Set<String> = wordSet(
        """
        escreve escreva escrever digite digita coloca coloque falta usa use adicione primeiro depois
        símbolo sinal tecla sem não meu minha seu sua no como sobre endereço palavra
        """,
    )

    val talkWordsByAtWord: Map<String, Set<String>> = run {
        val russian = russianNameRefusedWords + wordSet(
            """
            напиши введи поставь добавь забыл нет сначала потом символ знак значок без не моя твоя
            наша ваша эта та мой твой наш ваш у от с по как адрес почта почту слово
            """,
        )
        val dutch = wordSet(
            """
            schrijf typ type zet gebruik mist eerst dan symbool teken zonder geen mijn je jouw uw dat dit
            deze als uit over ook adres woord
            """,
        )
        val polish = wordSet("wpisz napisz dodaj najpierw potem znak symbol")
        mapOf(
            "arobase" to wordSet(
                """
                écris écrivez tape tapez tapes mets mettez ajoute ajoutez manque utilise utilisez puis
                ensuite symbole signe caractère sans pas est sur dans mon ma mes ton ta tes son sa ses
                notre votre comme adresse abord hui mot
                """,
            ),
            "chiocciola" to (italianNameRefusedWords + wordSet(
                """
                scrivi digita metti aggiungi inserisci usa manca prima poi subito simbolo segno senza
                non mia tua sua nostra vostra questa quella una è nel nella nello sul sulla dal dalla per
                su come indirizzo parola
                """,
            )),
            "apenstaartje" to dutch,
            "apestaartje" to dutch,
            "małpa" to polish,
            "malpa" to polish,
            "собака" to russian,
            "собачка" to russian,
            "sobaka" to russian,
            "zavináč" to wordSet(
                """
                napiš napište zadej přidej chybí nejdřív pak symbol znak bez je v ve k ke pro s se přes můj
                moje adresa slovo
                """,
            ),
        )
    }

    val mailboxWords: Set<String> = wordSet(
        """
        hello info support help contact sales billing jobs careers press admin office team orders
        enquiries inquiries feedback
        """,
    )

    val departmentWords: Set<String> = wordSet(
        """
        service marketing management privacy security legal finance media events editor admissions
        training recruitment booking bookings reservations commercial
        """,
    )

    val systemMailboxWords: Set<String> = wordSet("noreply no-reply webmaster postmaster")

    val neutralMailboxWords: Set<String> = mailboxWords + wordSet(
        """
        contacto contato contatto contatti kontakt ventas vendas vendite ventes verkauf verkoop
        sprzedaż sprzedaz soporte suporte supporto atendimento atención atencion reservas reservations
        réservations prenotazioni reservierung reserveringen rezerwacje büro buero bureau oficina
        escritorio escritório ufficio biuro kantoor service accueil recepción recepcion receção
        rezeption receptie recepcja réception reception administración administracion amministrazione
        administration sekretariat secretaría secretaria segreteria secrétariat secretariat facturación
        facturacion facturation rechnung fatture facturen pedidos commandes ordini bestellung
        bestellingen zamówienia zamowienia hola bonjour hallo ciao empleo bewerbung
        """,
    )

    val serviceHostWords: Set<String> = wordSet(
        """
        www web webmail mail email mx smtp imap pop pop3 ftp api app login signin signup accounts auth
        sso autodiscover autoconfig caldav carddav protection cdn static
        """,
    )

    val notMailboxWords: Set<String> = wordSet(
        """
        people everyone anyone someone customers users folks addresses address account accounts
        everybody inbox mail email emails website site page listed registered available shown found
        hosted posted located published register look looking check webmail login signup password
        settings messages calendar drive chat sold visit shop details tickets order orders sign log
        signed logged checkout launch scale cost work home school lunch dinner
        """,
    )

    val functionWords: Set<String> = wordSet(
        """
        a an the this that these those i me you he him she her it we us they them my your his its our
        their mine yours ours who which what whom whose and or but nor so if as than then there here in
        on at to of for from by with about over under up out off down into onto only just also now today
        online available free more less most is am are was were be been being do does did have has had
        will would can could may might must shall should not no yes when where while because one two
        three four five six seven eight nine ten back all any some each every both either live again
        once instead directly please too like
        """,
    )

    val namesAfterCue: Set<String> = wordSet("will may mark bill april june august")

    val nameParticles: Set<String> = wordSet(
        """
        de di da del della dello dei degli du des do dos das van von zu der den dem la las los le el al
        bin ibn af av
        """,
    )

    val proseHostWords: Set<String> =
        englishProseDomainWords - wordSet("three four five six seven eight nine ten") +
            wordSet("any every each some no another")

    val webVerbs: Set<String> = wordSet(
        """
        watch download buy get order shop stream find read play book browse check see try search view
        install purchase sell grab rent hear follow explore discover use learn configure deploy run
        build host open visit print scan
        """,
    )

    val symbolWords: Set<String> = wordSet(
        "dot dash hyphen underscore plus minus point period slash dat punkt punto ponto punt kropka",
    )

    val neutralFunctionWords: Set<String> =
        neutralNameRefusedWords + russianNameRefusedWords + portugueseNameRefusedWords + italianNameRefusedWords

    val germanFunctionWords: Set<String> = neutralNameRefusedWords + wordSet(
        """
        ist sind war nicht mehr mich dich uns euch mir dir ihn ihm sie er es wir ihr auf unter von
        vom zum zur im am hier da dort dann auch noch nur jetzt heute morgen gibt den dem des einen
        einem einer kein keine mein meine dein deine sein seine bin bist hat habe haben steht stehen
        läuft laufen liegt finde findest findet arbeite arbeitet arbeiten mal dazu
        """,
    )

    val germanDeterminers: Set<String> = wordSet(
        """
        der die das den dem des ein eine einen einem einer kein keine mein meine dein deine sein seine
        ihr ihre euer eure unser unsere
        """,
    )

    val germanCommandWords: Set<String> = wordSet(
        """
        schreib schreibe schreiben tippe gib setz setze füge nimm nutze benutze lösche erst zuerst
        danach besuche besuch öffne lies schau kauf bestell e-mail email mail adresse website
        webseite seite konto zeichen symbol
        """,
    )

    val germanWordsBeforeName: Set<String> = germanCommandWords + germanFunctionWords

    val nameVerbs: Set<String> = wordSet("mark bill will may grant chase sue rob skip pat")
    val functionSurnames: Set<String> = wordSet("he may will do so no can must back")
    val placeWords: Set<String> = wordSet("san santa saint sao são los las")
    val italianGluedEmailCueWords: List<String> = listOf("scrivi", "scrivimi", "manda")
    val spanishGluedEmailCueWords: List<String> = listOf(
        "escribe", "escribes", "escríbeme", "escribeme", "escribir",
        "envía", "envia", "envíame", "enviame", "enviar", "manda", "mándame", "mandame",
    )
}
