package com.envi.wispr.cleanup

import java.util.Locale

internal enum class SpokenPunctuationRole {
    MARK,
    LINE_BREAK,
    SYMBOL,
}

internal enum class SpokenSymbolSpacing {
    OPENS,
    CLOSES,
    JOINS,
}

internal enum class SpokenPunctuationCommand {
    PERIOD,
    COMMA,
    QUESTION_MARK,
    EXCLAMATION_MARK,
    COLON,
    SEMICOLON,
    LINE_BREAK,
    PARAGRAPH_BREAK,
    OPEN_PARENTHESIS,
    CLOSE_PARENTHESIS,
    OPEN_QUOTE,
    CLOSE_QUOTE,
    HYPHEN,
    ELLIPSIS,
    ;

    val role: SpokenPunctuationRole
        get() = when (this) {
            PERIOD, COMMA, QUESTION_MARK, EXCLAMATION_MARK, COLON, SEMICOLON -> SpokenPunctuationRole.MARK
            LINE_BREAK, PARAGRAPH_BREAK -> SpokenPunctuationRole.LINE_BREAK
            OPEN_PARENTHESIS, CLOSE_PARENTHESIS, OPEN_QUOTE, CLOSE_QUOTE, HYPHEN, ELLIPSIS ->
                SpokenPunctuationRole.SYMBOL
        }

    val spacing: SpokenSymbolSpacing?
        get() = when (this) {
            PERIOD, COMMA, QUESTION_MARK, EXCLAMATION_MARK, COLON, SEMICOLON, LINE_BREAK, PARAGRAPH_BREAK -> null
            OPEN_PARENTHESIS, OPEN_QUOTE -> SpokenSymbolSpacing.OPENS
            CLOSE_PARENTHESIS, CLOSE_QUOTE, ELLIPSIS -> SpokenSymbolSpacing.CLOSES
            HYPHEN -> SpokenSymbolSpacing.JOINS
        }
}

internal data class SpokenPunctuationRule(
    val command: SpokenPunctuationCommand,
    val spokenForms: List<String>,
    val replacement: String,
)

internal data class SpokenPunctuationHelpExample(
    val languageCode: String,
    val languageName: String,
    val startWord: String,
    val examplePhrase: String,
    val exampleSentence: String,
    val expectedSentence: String,
)

/**
 * Sole owner of non-English spoken punctuation tables and default start words (#2450, #3738, #1677),
 * ported from macOS `SpokenPunctuationRules.swift` (`b60e49a3be1d`). English keeps its existing
 * bare-word owners in `DeterministicCleanup` and `SpokenSymbols`.
 */
internal object SpokenPunctuationRules {
    private data class LanguageTable(
        val defaultStartWord: String,
        val rules: List<SpokenPunctuationRule>,
    )

    private val tables: Map<String, LanguageTable> = linkedMapOf(
        "de" to LanguageTable(
            defaultStartWord = "Diktiere",
            rules = listOf(
                SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("neuer Absatz", "neuen Absatz", "Neuabsatz"), "\n\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("neue Zeile"), "\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("Fragezeichen"), "?"),
                SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("Ausrufezeichen"), "!"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("Doppelpunkt"), ":"),
                SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("Semikolon", "Strichpunkt"), ";"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("Komma"), ","),
                SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("Punkt"), "."),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("linke Klammer", "Klammer auf"), "("),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("rechte Klammer", "Klammer zu"), ")"),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("Anführungszeichen unten", "Anführungszeichen auf"), "\u201E"),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("Anführungszeichen oben", "Anführungszeichen zu"), "\u201C"),
                SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("Bindestrich"), "-"),
                SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("Ellipse", "Auslassungspunkte"), "\u2026"),
            ),
        ),
        "fr" to LanguageTable(
            defaultStartWord = "Place",
            rules = listOf(
                SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("nouveau paragraphe"), "\n\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("nouvelle ligne", "à la ligne"), "\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("point d'interrogation"), "?"),
                SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("point d'exclamation"), "!"),
                SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("point-virgule"), ";"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("deux points"), ":"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("virgule"), ","),
                SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("point"), "."),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("parenthèse ouvrante"), "("),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("parenthèse fermante"), ")"),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("guillemet ouvrant"), "\u00AB\u00A0"),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("guillemet fermant"), "\u00A0\u00BB"),
                SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("trait d'union"), "-"),
                SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("points de suspension"), "\u2026"),
            ),
        ),
        "es" to LanguageTable(
            defaultStartWord = "Añade",
            rules = listOf(
                SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("nuevo párrafo"), "\n\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("nueva línea"), "\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("signo de interrogación"), "?"),
                SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("signo de exclamación"), "!"),
                SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("punto y coma"), ";"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("dos puntos"), ":"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("coma"), ","),
                SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("punto"), "."),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("paréntesis de apertura", "abrir paréntesis"), "("),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("paréntesis de cierre", "cerrar paréntesis"), ")"),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("abrir comillas", "comillas"), "\u201C"),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("comillas de cierre", "cerrar comillas"), "\u201D"),
                SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("guion"), "-"),
                SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("puntos suspensivos"), "\u2026"),
            ),
        ),
        "it" to LanguageTable(
            defaultStartWord = "Metti",
            rules = listOf(
                SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("nuovo paragrafo"), "\n\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("nuova riga"), "\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("punto interrogativo"), "?"),
                SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("punto esclamativo"), "!"),
                SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("punto e virgola"), ";"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("due punti"), ":"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("virgola"), ","),
                SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("punto"), "."),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("parentesi aperta", "parentesi tonda aperta"), "("),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("parentesi chiusa", "parentesi tonda chiusa"), ")"),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("apri virgolette"), "\u201C"),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("chiudi virgolette"), "\u201D"),
                SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("trattino"), "-"),
                SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("puntini di sospensione"), "\u2026"),
            ),
        ),
        "pl" to LanguageTable(
            defaultStartWord = "Dyktuj",
            rules = listOf(
                SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("nowy akapit"), "\n\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("nowy wiersz", "od nowej linii", "nowa linia", "nową linię"), "\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("znak zapytania"), "?"),
                SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("wykrzyknik", "znak wykrzyknika"), "!"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("dwukropek"), ":"),
                SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("średnik"), ";"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("przecinek"), ","),
                SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("kropkę", "kropka"), "."),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("otwórz nawias"), "("),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("zamknij nawias"), ")"),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("otwórz cudzysłów", "otwórz podwójny cudzysłów"), "\u201E"),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("zamknij cudzysłów", "zamknij podwójny cudzysłów"), "\u201D"),
                SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("kreska", "kreskę", "łącznik"), "-"),
                SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("wielokropek"), "\u2026"),
            ),
        ),
        "ru" to LanguageTable(
            defaultStartWord = "Вставить",
            rules = listOf(
                SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("новый абзац"), "\n\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("новая линия", "новую линию", "новая строка", "новую строку"), "\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("вопросительный знак", "знак вопроса"), "?"),
                SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("восклицательный знак", "знак восклицания"), "!"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("двоеточие"), ":"),
                SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("точка с запятой", "точку с запятой", "точка запятой", "точку запятой"), ";"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("запятая", "запятую"), ","),
                SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("точку", "точка"), "."),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("скобка открывается", "открыть скобку", "открывающая скобка"), "("),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("скобка закрывается", "закрыть скобку"), ")"),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("кавычки открываются", "открыть кавычки"), "\u00AB"),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("кавычки закрываются", "закрыть кавычки"), "\u00BB"),
                SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("дефис"), "-"),
                SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("многоточие"), "\u2026"),
            ),
        ),
        "pt" to LanguageTable(
            defaultStartWord = "Escreva",
            rules = listOf(
                SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("novo parágrafo"), "\n\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("nova linha"), "\n"),
                SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("ponto de interrogação"), "?"),
                SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("ponto de exclamação"), "!"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("dois pontos"), ":"),
                SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("ponto e vírgula", "ponto-e-vírgula"), ";"),
                SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("vírgula"), ","),
                SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("ponto final", "ponto"), "."),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("abrir parêntese", "abre parêntese", "abrir parênteses", "abre parênteses", "abrir parêntesis"), "("),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("fechar parêntese", "fecha parêntese", "fechar parênteses", "fecha parênteses", "fechar parêntesis"), ")"),
                SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("abrir aspas", "abre aspas", "citação"), "\u201C"),
                SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("fechar aspas", "fecha aspas", "terminar citação"), "\u201D"),
                SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("hífen"), "-"),
                SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("reticências"), "\u2026"),
            ),
        ),
    )

    private data class HelpExampleSpec(
        val languageName: String,
        val commaForm: String,
        val leftWord: String,
        val rightWord: String,
    )

    private val helpExampleSpecs: Map<String, HelpExampleSpec> = linkedMapOf(
        "de" to HelpExampleSpec("German", "Komma", "Hallo", "bitte"),
        "fr" to HelpExampleSpec("French", "virgule", "Bonjour", "merci"),
        "es" to HelpExampleSpec("Spanish", "coma", "Hola", "gracias"),
        "it" to HelpExampleSpec("Italian", "virgola", "Ciao", "grazie"),
        "pl" to HelpExampleSpec("Polish", "przecinek", "Cześć", "proszę"),
        "ru" to HelpExampleSpec("Russian", "запятую", "Привет", "спасибо"),
        "pt" to HelpExampleSpec("Portuguese", "vírgula", "Olá", "obrigado"),
    )

    init {
        require(helpExampleSpecs.keys == tables.keys) {
            "Help examples must cover every spoken punctuation language"
        }
    }

    val supportedLanguages: List<String> = tables.keys.toList()

    fun helpExamples(): List<SpokenPunctuationHelpExample> =
        tables.map { (code, table) ->
            val spec = helpExampleSpecs.getValue(code)
            val commaRule = table.rules.first { it.command == SpokenPunctuationCommand.COMMA }
            require(spec.commaForm in commaRule.spokenForms) {
                "Comma form '${spec.commaForm}' missing from $code rules"
            }
            SpokenPunctuationHelpExample(
                languageCode = code,
                languageName = spec.languageName,
                startWord = table.defaultStartWord,
                examplePhrase = "${table.defaultStartWord} ${spec.commaForm}",
                exampleSentence = "${spec.leftWord} ${table.defaultStartWord} ${spec.commaForm} ${spec.rightWord}",
                expectedSentence = "${spec.leftWord}${commaRule.replacement} ${spec.rightWord}",
            )
        }

    fun rules(language: String): List<SpokenPunctuationRule>? = tables[baseCode(language)]?.rules

    fun defaultStartWord(language: String): String? = tables[baseCode(language)]?.defaultStartWord

    fun spokenForms(language: String): List<String>? =
        rules(language)?.filter { it.command.role != SpokenPunctuationRole.SYMBOL }?.flatMap { it.spokenForms }

    internal fun baseCode(language: String): String =
        language.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
}
