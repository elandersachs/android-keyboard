package org.futo.voiceinput.shared.live

/**
 * Turns what the models wrote into what the speaker meant, for the two things
 * the models get literally right and practically wrong:
 *
 *  - punctuation said aloud ("question mark", "comma", "new paragraph") is
 *    written out as words; it becomes the mark itself;
 *  - hesitation sounds ("um", "uh") are transcribed faithfully; they are dropped.
 *
 * The models already punctuate on their own, so the spoken marks matter most
 * for the ones a model cannot guess: question marks and line breaks.
 *
 * Deliberately NOT converted, because they are ordinary words in dictation,
 * and in medical dictation especially: "colon", "semicolon", "dash", and
 * "period" in the middle of a sentence ("a long period of time"). "Period" is
 * only treated as a full stop when the model heard it as a sentence of its
 * own ("...looking theme. Period.").
 */
internal object SpokenText {
    private val ignoreCase = RegexOption.IGNORE_CASE

    // Each spoken mark replaces itself and any punctuation the model put
    // around it ("megabytes, question mark." -> "megabytes?").
    private val questionMark = Regex("""[\s,.;:!?]*\bquestion mark\b[,.;:!?]*""", ignoreCase)
    private val exclamation = Regex("""[\s,.;:!?]*\bexclamation (?:point|mark)\b[,.;:!?]*""", ignoreCase)
    private val comma = Regex("""[\s,.;:!?]*\bcomma\b[,.;:!?]*""", ignoreCase)
    // Line breaks keep the full stop of the sentence before them.
    private val newParagraph = Regex("""\s*[,;:]?\s*\bnew paragraph\b[,.;:!?]*\s*""", ignoreCase)
    private val newLine = Regex("""\s*[,;:]?\s*\bnew line\b[,.;:!?]*\s*""", ignoreCase)
    private val periodAfterSentence = Regex("""([.!?])\s+period\b[.!?]?""", ignoreCase)
    private val periodAlone = Regex("""^\s*period[.!?]?\s*$""", ignoreCase)

    private const val FILLER = """(?:um+|uh+|uhm+|erm+)"""
    // A filler opening a sentence takes its capital letter with it; give the
    // capital to the word that follows.
    private val fillerAtSentenceStart = Regex("""(^|[.!?]\s+|\n)$FILLER\b[,.]?\s+(\w)""", ignoreCase)
    private val fillerInsideSentence = Regex(""",?\s+$FILLER\b,?""", ignoreCase)
    private val fillerAlone = Regex("""^$FILLER[,.]?$""", ignoreCase)

    fun tidy(text: String): String {
        var t = text
        t = questionMark.replace(t, "?")
        t = exclamation.replace(t, "!")
        t = comma.replace(t, ",")
        t = newParagraph.replace(t, "\n\n")
        t = newLine.replace(t, "\n")
        t = periodAfterSentence.replace(t) { it.groupValues[1] }
        t = periodAlone.replace(t, "")
        t = fillerAtSentenceStart.replace(t) { it.groupValues[1] + it.groupValues[2].uppercase() }
        t = fillerInsideSentence.replace(t, "")
        t = fillerAlone.replace(t.trim(' '), "")
        return t.trim(' ')
    }
}
