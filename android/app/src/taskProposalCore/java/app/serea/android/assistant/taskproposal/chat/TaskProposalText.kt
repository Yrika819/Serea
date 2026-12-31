package app.serea.android.assistant.taskproposal.chat

import app.serea.android.tasks.TaskProposal

/*
 * A proposed title and description are shown to the person who decides, so what
 * they read must be what is stored. A proposal that breaks a rule here is
 * refused whole; nothing is removed or replaced. Tasks typed by hand are not
 * checked by these rules.
 */

/** Marks that change the direction text is shown in. */
private val DIRECTION_MARKS = listOf(0x061C..0x061C, 0x200E..0x200F, 0x202A..0x202E, 0x2066..0x2069)

/** Characters that leave no visible trace on their own, beyond spaces and format characters. */
private val INVISIBLE = listOf(
    0x034F..0x034F, 0x115F..0x1160, 0x17B4..0x17B5, 0x180B..0x180F, 0x2060..0x206F,
    0x2800..0x2800, 0x3164..0x3164, 0xFE00..0xFE0F, 0xFFA0..0xFFA0, 0xFFF0..0xFFF8,
    0x1BCA0..0x1BCA3, 0x1D173..0x1D17A, 0xE0000..0xE0FFF,
)

/**
 * A title is one line with something visible in it. The zero-width joiner of
 * combined emoji is allowed beside visible characters.
 */
internal fun isReadableProposalTitle(title: String): Boolean {
    val points = title.codePoints().toArray()
    return points.none { Character.isISOControl(it) || it.isDirectionMark() || it.isLineSeparator() } &&
        points.any { it.isVisible() }
}

/** A description may have lines and tabs, and no other control character. */
internal fun isReadableProposalDescription(description: String): Boolean =
    description.codePoints().toArray().none {
        it.isDirectionMark() ||
            (Character.isISOControl(it) && it != '\n'.code && it != '\r'.code && it != '\t'.code)
    }

internal fun TaskProposal.hasReadableText(): Boolean =
    isReadableProposalTitle(title.orEmpty()) && isReadableProposalDescription(description.orEmpty())

private fun Int.isDirectionMark(): Boolean = DIRECTION_MARKS.any { this in it }

private fun Int.isLineSeparator(): Boolean = this == 0x2028 || this == 0x2029

private fun Int.isVisible(): Boolean = !Character.isWhitespace(this) && !Character.isSpaceChar(this) &&
    Character.getType(this) != Character.FORMAT.toInt() && INVISIBLE.none { this in it }
