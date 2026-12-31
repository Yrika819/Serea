package app.serea.android.assistant.taskproposal.chat

import app.serea.android.CloudTaskProposalReader
import app.serea.android.tasks.ProposalValidation
import app.serea.android.tasks.TaskPriority
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.validate
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.time.LocalDate
import java.time.LocalTime

internal const val PROPOSE_TASK_ADD = "propose_task_add"

/**
 * Reads at most one "add a task" proposal from a completed reply. The reply is
 * untrusted: anything outside the exact shape below rejects the whole proposal,
 * and no value is repaired or guessed. The reply's text is handled elsewhere,
 * so a rejected proposal leaves the chat reply as it was.
 *
 * Accepted: one call in the whole response, of the form
 * `{"function":{"name":"propose_task_add","arguments":{...}}}`, whose arguments
 * are the string fields `title` (required), `description`, `due_date`
 * (YYYY-MM-DD), `due_time` (HH:MM), `time_zone` (IANA) and `priority`
 * (low, normal or high). The title and description must also pass
 * [hasReadableText]. The proposal id is made here, never taken from the reply.
 */
internal class TaskProposalToolReader : CloudTaskProposalReader {
    override fun tools(): JsonArray = JsonParser.parseString(DECLARATION).asJsonArray

    override fun read(lines: List<String>): TaskProposal? = try {
        val calls = mutableListOf<JsonElement>()
        for (line in lines) {
            // Gson keeps the last of two equal keys, which would hide the first.
            require(hasUniqueKeys(line))
            val response = JsonParser.parseString(line).asJsonObject
            // "length" and the like mean the model was cut off.
            response.get("done_reason")?.let { require(it.isString() && it.asString == "stop") }
            val message = response.get("message") ?: continue
            val lineCalls = message.asJsonObject.get("tool_calls") ?: continue
            lineCalls.asJsonArray.forEach(calls::add)
        }
        proposalFrom(calls.single())
    } catch (_: Exception) {
        // The reason is not kept: it could quote the reply.
        null
    }

    private fun proposalFrom(call: JsonElement): TaskProposal? {
        val function = call.asJsonObject.only("function").getAsJsonObject("function")
            .only("name", "arguments")
        val name = function.get("name")
        require(name.isString() && name.asString == PROPOSE_TASK_ADD)
        val arguments = function.getAsJsonObject("arguments")
        require(arguments.keySet().all { it in ARGUMENTS })
        fun text(key: String): String? = arguments.get(key)?.let {
            require(it.isString())
            it.asString
        }
        val proposal = TaskProposal(
            operation = TaskProposalOperation.CREATE,
            title = requireNotNull(text("title")),
            description = text("description"),
            dueDate = text("due_date")?.let { require(DATE.matches(it)); LocalDate.parse(it) },
            dueTime = text("due_time")?.let { require(TIME.matches(it)); LocalTime.parse(it) },
            timeZoneId = text("time_zone"),
            priority = text("priority")?.let { requireNotNull(PRIORITIES[it]) },
        )
        // Lengths, dates against zones and the rest are the task book's own rules.
        return proposal.takeIf { it.hasReadableText() && it.validate() == ProposalValidation.Valid }
    }

    private fun JsonObject.only(vararg keys: String): JsonObject = apply { require(keySet() == keys.toSet()) }

    private fun JsonElement.isString(): Boolean = isJsonPrimitive && asJsonPrimitive.isString

    private fun hasUniqueKeys(line: String): Boolean {
        val reader = JsonReader(StringReader(line))
        fun value(depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val seen = HashSet<String>()
                    while (reader.hasNext()) {
                        if (!seen.add(reader.nextName()) || !value(depth + 1)) return false
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) if (!value(depth + 1)) return false
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
            return true
        }
        return value(0) && reader.peek() == JsonToken.END_DOCUMENT
    }

    private companion object {
        const val MAX_DEPTH = 16
        val ARGUMENTS = setOf("title", "description", "due_date", "due_time", "time_zone", "priority")
        val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        val TIME = Regex("[0-9]{2}:[0-9]{2}")
        val PRIORITIES = mapOf("low" to TaskPriority.LOW, "normal" to TaskPriority.NORMAL, "high" to TaskPriority.HIGH)
        const val DECLARATION = """[{"type":"function","function":{"name":"propose_task_add",""" +
            """"description":"Propose adding one task. The user decides whether to add it.",""" +
            """"parameters":{"type":"object","properties":{"title":{"type":"string"},""" +
            """"description":{"type":"string"},"due_date":{"type":"string","description":"YYYY-MM-DD"},""" +
            """"due_time":{"type":"string","description":"HH:MM"},""" +
            """"time_zone":{"type":"string","description":"IANA time zone"},""" +
            """"priority":{"type":"string","enum":["low","normal","high"]}},""" +
            """"required":["title"],"additionalProperties":false}}}]"""
    }
}
