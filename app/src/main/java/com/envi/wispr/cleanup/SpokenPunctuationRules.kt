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
    SPACED,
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
    OPEN_SQUARE_BRACKET,
    CLOSE_SQUARE_BRACKET,
    OPEN_BRACE,
    CLOSE_BRACE,
    OPEN_ANGLE_BRACKET,
    CLOSE_ANGLE_BRACKET,
    OPEN_QUOTE,
    CLOSE_QUOTE,
    OPEN_SINGLE_QUOTE,
    CLOSE_SINGLE_QUOTE,
    HYPHEN,
    UNDERSCORE,
    APOSTROPHE,
    EM_DASH,
    EN_DASH,
    ELLIPSIS,
    AMPERSAND,
    PLUS_SIGN,
    EQUALS_SIGN,
    VERTICAL_BAR,
    ASTERISK,
    HASH_SIGN,
    TILDE,
    ;

    val role: SpokenPunctuationRole
        get() = when (this) {
            PERIOD, COMMA, QUESTION_MARK, EXCLAMATION_MARK, COLON, SEMICOLON -> SpokenPunctuationRole.MARK
            LINE_BREAK, PARAGRAPH_BREAK -> SpokenPunctuationRole.LINE_BREAK
            OPEN_PARENTHESIS, CLOSE_PARENTHESIS, OPEN_SQUARE_BRACKET, CLOSE_SQUARE_BRACKET,
            OPEN_BRACE, CLOSE_BRACE, OPEN_ANGLE_BRACKET, CLOSE_ANGLE_BRACKET,
            OPEN_QUOTE, CLOSE_QUOTE, OPEN_SINGLE_QUOTE, CLOSE_SINGLE_QUOTE,
            HYPHEN, UNDERSCORE, APOSTROPHE, EM_DASH, EN_DASH, ELLIPSIS,
            AMPERSAND, PLUS_SIGN, EQUALS_SIGN, VERTICAL_BAR, ASTERISK, HASH_SIGN, TILDE ->
                SpokenPunctuationRole.SYMBOL
        }

    val spacing: SpokenSymbolSpacing?
        get() = when (this) {
            PERIOD, COMMA, QUESTION_MARK, EXCLAMATION_MARK, COLON, SEMICOLON, LINE_BREAK, PARAGRAPH_BREAK -> null
            OPEN_PARENTHESIS, OPEN_SQUARE_BRACKET, OPEN_BRACE, OPEN_ANGLE_BRACKET,
            OPEN_QUOTE, OPEN_SINGLE_QUOTE, HASH_SIGN, TILDE -> SpokenSymbolSpacing.OPENS
            CLOSE_PARENTHESIS, CLOSE_SQUARE_BRACKET, CLOSE_BRACE, CLOSE_ANGLE_BRACKET,
            CLOSE_QUOTE, CLOSE_SINGLE_QUOTE, ELLIPSIS, ASTERISK -> SpokenSymbolSpacing.CLOSES
            HYPHEN, UNDERSCORE, APOSTROPHE, EM_DASH -> SpokenSymbolSpacing.JOINS
            EN_DASH, AMPERSAND, PLUS_SIGN, EQUALS_SIGN, VERTICAL_BAR -> SpokenSymbolSpacing.SPACED
        }
}

internal data class SpokenPunctuationRule(
    val command: SpokenPunctuationCommand,
    val spokenForms: List<String>,
    val replacement: String,
)

/**
 * Sole owner of non-English spoken punctuation tables and default start words (#2450, #3738, #1677),
 * ported verbatim from macOS `SpokenPunctuationRules.swift` (`b60e49a3be1d`).
 */
internal object SpokenPunctuationRules {
    val supportedLanguages: List<String> = listOf("de", "fr", "es", "it", "pl", "ru", "pt")

    fun rules(language: String): List<SpokenPunctuationRule>? = when (baseCode(language)) {
        "de" -> german
        "fr" -> french
        "es" -> spanish
        "it" -> italian
        "pl" -> polish
        "ru" -> russian
        "pt" -> portuguese
        else -> null
    }

    fun defaultStartWord(language: String): String? = when (baseCode(language)) {
        "de" -> "Diktiere"
        "fr" -> "Place"
        "es" -> "Añade"
        "it" -> "Metti"
        "pl" -> "Dyktuj"
        "ru" -> "Вставить"
        "pt" -> "Escreva"
        else -> null
    }

    fun spokenForms(language: String): List<String>? =
        rules(language)?.filter { it.command.role != SpokenPunctuationRole.SYMBOL }?.flatMap { it.spokenForms }

    fun activeStartWordRules(language: String, englishPeriodWord: Boolean = true): List<SpokenPunctuationRule>? =
        if (baseCode(language) == "en") englishRules(englishPeriodWord) else rules(language)

    fun englishRules(periodWord: Boolean): List<SpokenPunctuationRule> =
        if (periodWord) english
        else english.map { rule ->
            if (rule.command == SpokenPunctuationCommand.PERIOD) {
                rule.copy(spokenForms = rule.spokenForms.filter { it != "period" })
            } else {
                rule
            }
        }

    internal fun baseCode(language: String): String =
        language.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')

    private val german = listOf(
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
    )

    private val french = listOf(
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
    )

    private val spanish = listOf(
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
    )

    private val italian = listOf(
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
    )

    private val polish = listOf(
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
    )

    private val russian = listOf(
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
    )

    private val portuguese = listOf(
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
    )

    private val english = listOf(
        SpokenPunctuationRule(SpokenPunctuationCommand.PARAGRAPH_BREAK, listOf("new paragraph"), "\n\n"),
        SpokenPunctuationRule(SpokenPunctuationCommand.LINE_BREAK, listOf("new line"), "\n"),
        SpokenPunctuationRule(SpokenPunctuationCommand.QUESTION_MARK, listOf("question mark"), "?"),
        SpokenPunctuationRule(SpokenPunctuationCommand.EXCLAMATION_MARK, listOf("exclamation mark", "exclamation point"), "!"),
        SpokenPunctuationRule(SpokenPunctuationCommand.COLON, listOf("colon"), ":"),
        SpokenPunctuationRule(SpokenPunctuationCommand.SEMICOLON, listOf("semicolon"), ";"),
        SpokenPunctuationRule(SpokenPunctuationCommand.COMMA, listOf("comma"), ","),
        SpokenPunctuationRule(SpokenPunctuationCommand.PERIOD, listOf("period", "full stop"), "."),
        SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_PARENTHESIS, listOf("open parenthesis", "open paren", "left parenthesis", "left paren"), "("),
        SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_PARENTHESIS, listOf("close parenthesis", "close paren", "right parenthesis", "right paren"), ")"),
        SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_SQUARE_BRACKET, listOf("open square bracket", "left square bracket"), "["),
        SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_SQUARE_BRACKET, listOf("close square bracket", "right square bracket"), "]"),
        SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_BRACE, listOf("open curly bracket", "open curly brace", "open brace", "left curly bracket", "left curly brace", "left brace"), "{"),
        SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_BRACE, listOf("close curly bracket", "close curly brace", "close brace", "right curly bracket", "right curly brace", "right brace"), "}"),
        SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_ANGLE_BRACKET, listOf("open angle bracket", "left angle bracket"), "<"),
        SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_ANGLE_BRACKET, listOf("close angle bracket", "right angle bracket"), ">"),
        SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_QUOTE, listOf("open double quote", "begin double quote", "open quotes", "begin quotes", "open quote", "begin quote"), "\""),
        SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_QUOTE, listOf("close double quote", "end double quote", "close quotes", "end quotes", "close quote", "end quote", "unquote"), "\""),
        SpokenPunctuationRule(SpokenPunctuationCommand.OPEN_SINGLE_QUOTE, listOf("open single quote", "begin single quote"), "'"),
        SpokenPunctuationRule(SpokenPunctuationCommand.CLOSE_SINGLE_QUOTE, listOf("close single quote", "end single quote"), "'"),
        SpokenPunctuationRule(SpokenPunctuationCommand.HYPHEN, listOf("hyphen"), "-"),
        SpokenPunctuationRule(SpokenPunctuationCommand.UNDERSCORE, listOf("underscore"), "_"),
        SpokenPunctuationRule(SpokenPunctuationCommand.APOSTROPHE, listOf("apostrophe"), "'"),
        SpokenPunctuationRule(SpokenPunctuationCommand.EM_DASH, listOf("em dash"), "\u2014"),
        SpokenPunctuationRule(SpokenPunctuationCommand.EN_DASH, listOf("en dash"), "\u2013"),
        SpokenPunctuationRule(SpokenPunctuationCommand.ELLIPSIS, listOf("ellipsis"), "\u2026"),
        SpokenPunctuationRule(SpokenPunctuationCommand.AMPERSAND, listOf("ampersand"), "&"),
        SpokenPunctuationRule(SpokenPunctuationCommand.PLUS_SIGN, listOf("plus sign"), "+"),
        SpokenPunctuationRule(SpokenPunctuationCommand.EQUALS_SIGN, listOf("equals sign", "equal sign"), "="),
        SpokenPunctuationRule(SpokenPunctuationCommand.VERTICAL_BAR, listOf("vertical bar"), "|"),
        SpokenPunctuationRule(SpokenPunctuationCommand.ASTERISK, listOf("asterisk"), "*"),
        SpokenPunctuationRule(SpokenPunctuationCommand.HASH_SIGN, listOf("hash sign", "number sign"), "#"),
        SpokenPunctuationRule(SpokenPunctuationCommand.TILDE, listOf("tilde"), "~"),
    )
}
