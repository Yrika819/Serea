package app.serea.android.assistant.taskproposal.chat

import app.serea.android.tasks.TaskPriority
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalOperation
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What counts as a proposal. Anything else in a reply is not one. */
class TaskProposalToolReaderTest {
    private val reader = TaskProposalToolReader()

    private fun call(arguments: String = """{"title":"a"}""", name: String = PROPOSE_TASK_ADD) =
        """{"function":{"name":"$name","arguments":$arguments}}"""

    private fun line(vararg calls: String, done: Boolean = true) =
        """{"message":{"content":"","tool_calls":[${calls.joinToString(",")}]},"done":$done}"""

    private fun read(vararg lines: String): TaskProposal? = reader.read(lines.toList())

    private fun rejected(label: String, vararg lines: String) = assertNull(label, read(*lines))

    private fun rejectedArguments(arguments: String) = rejected(arguments, line(call(arguments)))

    @Test fun everyAllowedFieldIsTakenAsItIs() {
        val proposal = read(
            line(
                call(
                    """{"title":" 題名 ","description":"説明","due_date":"2027-01-31","due_time":"09:05",""" +
                        """"time_zone":"Asia/Tokyo","priority":"high"}""",
                ),
            ),
        )!!
        assertEquals(TaskProposalOperation.CREATE, proposal.operation)
        assertEquals(" 題名 ", proposal.title)
        assertEquals("説明", proposal.description)
        assertEquals(LocalDate.of(2027, 1, 31), proposal.dueDate)
        assertEquals(LocalTime.of(9, 5), proposal.dueTime)
        assertEquals("Asia/Tokyo", proposal.timeZoneId)
        assertEquals(TaskPriority.HIGH, proposal.priority)
        assertNull(proposal.targetTaskId)
        assertNull(proposal.expectedRevision)
    }

    @Test fun aTitleAloneIsEnoughAndTheIdIsMadeHere() {
        val first = read(line(call()))!!
        val second = read(line(call()))!!
        assertEquals(first.proposalId, UUID.fromString(first.proposalId).toString())
        assertNotEquals(first.proposalId, second.proposalId)
        assertNull(first.priority)
        assertNull(first.dueDate)
    }

    @Test fun theCallMayComeBeforeTheLastLineWithAStopReason() {
        val proposal = read(
            line(call(), done = false),
            """{"message":{"content":"ok"},"done":true,"done_reason":"stop"}""",
        )
        assertEquals("a", proposal!!.title)
    }

    @Test fun onlyOneCallOfTheOneKnownNameIsAccepted() {
        rejected("no call", """{"message":{"content":"a"},"done":true}""")
        rejected("empty list", line())
        rejected("two in a line", line(call(), call()))
        rejected("two across lines", line(call(), done = false), line(call()))
        rejected("unknown name", line(call(name = "delete_task")))
        rejected("unknown beside known", line(call(), call(name = "update_task")))
        rejected("list is not an array", """{"message":{"tool_calls":{}},"done":true}""")
        rejected("list is null", """{"message":{"tool_calls":null},"done":true}""")
        rejected("message is not an object", """{"message":[],"done":true}""")
        rejected("cut off", """{"message":{"tool_calls":[${call()}]},"done":true,"done_reason":"length"}""")
    }

    @Test fun nothingBesideTheNameAndArgumentsIsAccepted() {
        rejected("call id", line("""{"id":"call_1","function":{"name":"$PROPOSE_TASK_ADD","arguments":{"title":"a"}}}"""))
        rejected("call type", line("""{"type":"function","function":{"name":"$PROPOSE_TASK_ADD","arguments":{"title":"a"}}}"""))
        rejected("function index", line("""{"function":{"index":0,"name":"$PROPOSE_TASK_ADD","arguments":{"title":"a"}}}"""))
        rejected("no arguments", line("""{"function":{"name":"$PROPOSE_TASK_ADD"}}"""))
        rejected("arguments as text", line(call("\"{\\\"title\\\":\\\"a\\\"}\"")))
        for (field in listOf("id", "proposal_id", "approved", "expires_at", "status", "target_task_id", "tags")) {
            rejectedArguments("""{"title":"a","$field":"1"}""")
        }
    }

    @Test fun repeatedKeysRejectTheProposalWhereverTheyAre() {
        rejectedArguments("""{"title":"a","title":"b"}""")
        rejected("two lists", """{"message":{"tool_calls":[${call()}],"tool_calls":[]},"done":true}""")
        rejected("two messages", """{"message":{"content":"a"},"message":{"tool_calls":[${call()}]},"done":true}""")
    }

    @Test fun wrongTypesAndValuesAreNotRepaired() {
        for (arguments in listOf(
            """{}""",
            """{"description":"a"}""",
            """{"title":1}""",
            """{"title":null}""",
            """{"title":["a"]}""",
            """{"title":"  "}""",
            """{"title":"\ud800"}""",
            """{"title":"a","description":null}""",
            """{"title":"a","priority":1}""",
            """{"title":"a","priority":"HIGH"}""",
            """{"title":"a","priority":"urgent"}""",
            """{"title":"a","due_date":"2027-1-5"}""",
            """{"title":"a","due_date":"2027-02-30"}""",
            """{"title":"a","due_date":"+12027-01-01"}""",
            """{"title":"a","due_date":"tomorrow"}""",
            """{"title":"a","due_date":20270101}""",
            """{"title":"a","due_date":"2027-01-01","due_time":"9:00","time_zone":"Asia/Tokyo"}""",
            """{"title":"a","due_date":"2027-01-01","due_time":"24:00","time_zone":"Asia/Tokyo"}""",
            """{"title":"a","due_date":"2027-01-01","due_time":"09:00:00","time_zone":"Asia/Tokyo"}""",
            """{"title":"a","due_date":"2027-01-01","due_time":"09:00"}""",
            """{"title":"a","due_time":"09:00","time_zone":"Asia/Tokyo"}""",
            """{"title":"a","time_zone":"Asia/Tokyo"}""",
            """{"title":"a","due_date":"2027-01-01","time_zone":"Mars/Base"}""",
            """{"title":"a","due_date":"2027-01-01","time_zone":"+09:00"}""",
            // The hour that this zone skips.
            """{"title":"a","due_date":"2027-03-14","due_time":"02:30","time_zone":"America/New_York"}""",
        )) rejectedArguments(arguments)
    }

    @Test fun tooLongValuesAreNotShortened() {
        assertEquals(200, read(line(call("""{"title":"${"a".repeat(200)}"}""")))!!.title!!.length)
        rejectedArguments("""{"title":"${"a".repeat(201)}"}""")
        rejectedArguments("""{"title":"a","description":"${"a".repeat(10_001)}"}""")
    }

    /** Written as JSON escapes, so that each character reaches the reader exactly. */
    private fun escaped(text: String) = text.map { "\\u%04x".format(it.code) }.joinToString("")

    private fun titleRead(title: String) = read(line(call("""{"title":"${escaped(title)}"}""")))?.title

    private fun descriptionRead(description: String) =
        read(line(call("""{"title":"a","description":"${escaped(description)}"}""")))?.description

    private val directionMarks = listOf('\u061C', '\u200E', '\u200F') + ('\u202A'..'\u202E') + ('\u2066'..'\u2069')

    @Test fun aTitleWithALineBreakControlOrDirectionMarkIsRejected() {
        val refused = directionMarks +
            listOf('\n', '\r', '\t', '\u0000', '\u001B', '\u007F', '\u0085', '\u2028', '\u2029')
        for (character in refused) assertNull("U+%04X".format(character.code), titleRead("a${character}b"))
    }

    @Test fun aTitleWithNothingToSeeIsRejected() {
        val invisible = listOf(
            "\u200B", "\u200C", "\u200D", "\u2060", "\uFEFF", "\u00AD", "\u034F", "\u115F", "\u3164",
            "\uFFA0", "\uFE0F", "\u2800", "\u00A0", "\u3000", " \u200B ", "\u200D\uFE0F",
            // A tag character, outside the first plane.
            "\uDB40\uDC41",
        )
        for (title in invisible) assertNull(escaped(title), titleRead(title))
    }

    @Test fun emojiAndOrdinaryWritingAreKeptAsTheyAre() {
        val accepted = listOf(
            "牛乳を買う", "Buy milk", "\u200Ba", "👨‍👩‍👧 の予定", "👩🏽‍💻", "❤️", "1️⃣ 番目", "🏳️‍🌈",
            "می\u200Cخواهم", "שלום", "مرحبا", "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC7F",
        )
        for (title in accepted) assertEquals(title, titleRead(title))
    }

    @Test fun aDescriptionKeepsLinesAndTabsAndRefusesOtherControlsAndDirectionMarks() {
        for (description in listOf("一行目\n二行目\tタブ\r\n終わり", "👩‍💻\u2028次", "")) {
            assertEquals(description, descriptionRead(description))
        }
        for (character in directionMarks + listOf('\u0000', '\u000B', '\u000C', '\u001B', '\u007F', '\u0085')) {
            assertNull("U+%04X".format(character.code), descriptionRead("a${character}b"))
        }
    }

    @Test fun brokenOrDeeplyNestedLinesReject() {
        rejected("not JSON", "tool_calls")
        rejected("trailing text", line(call()) + " {}")
        rejected("deep", """{"message":{"x":${"[".repeat(40)}${"]".repeat(40)},"tool_calls":[${call()}]},"done":true}""")
    }
}
