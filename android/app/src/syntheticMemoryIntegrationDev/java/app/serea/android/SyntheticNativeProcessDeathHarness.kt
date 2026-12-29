package app.serea.android

import android.content.Context
import android.os.Process
import android.util.Log
import app.serea.android.core.EmbeddedCoreAdapter
import kotlinx.coroutines.runBlocking
import uniffi.serea_android_bridge.syntheticMemorySearchTextFixture
import java.util.UUID
import java.util.concurrent.TimeUnit

/** CI-only synthetic fixture. The debug receiver checks the isolated namespace,
 * disposable emulator, and one-run authorization before reflectively invoking it.
 * It is absent unless both Embedded Core and the synthetic integration are opted in.
 */
internal object SyntheticNativeProcessDeathHarness {
    private const val PREFS = "synthetic-native-process-death"
    private const val USER_ID = "a1"
    private const val ASSISTANT_ID = "a2"

    @JvmStatic
    fun run(context: Context, phase: String, token: String, requestId: String) = runBlocking {
        check(context.packageName == "app.serea.android.isolated")
        check(token.matches(Regex("[A-Za-z0-9-]{1,120}")))
        check(requestId.matches(Regex("[A-Za-z0-9-]{1,120}")))
        val suffix = UUID.nameUUIDFromBytes(token.toByteArray(Charsets.UTF_8)).toString()
        val conversationId = "synthetic-chat-native-$suffix"
        val database = SereaHistoryDatabase.open(context)
        val dao = database.historyDao()
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cipher = KeystoreAesGcm("serea-history-v1")
        val core = EmbeddedCoreAdapter(context)
        val handle = core.initialize().get(20, TimeUnit.SECONDS)
        when (phase) {
            "native-memory-seed" -> {
                check(dao.conversations().isEmpty() && dao.activeSyntheticOutboxCount() == 0)
                check(preferences.all.isEmpty())
                val history = ConversationRepository(dao, cipher, recordSyntheticCompletions = true)
                history.createWithFirstMessage(conversationId, "Synthetic native process death", StoredMessage(
                    USER_ID, conversationId, MessageRole.USER, "Synthetic preference: Kyoto",
                    DataClassification.PUBLIC, 1, "PENDING", DataOrigin.USER_AUTHORED,
                ))
                history.completeTurn(USER_ID, StoredMessage(
                    ASSISTANT_ID, conversationId, MessageRole.ASSISTANT, "Synthetic answer",
                    DataClassification.PUBLIC, 2, "COMPLETED", DataOrigin.MODEL_OUTPUT,
                ))
                val worker = SyntheticMemoryOutboxWorker(database, cipher, clock = { 10L }, afterNative = {
                    val claimed = checkNotNull(dao.completedTurn(USER_ID))
                    check(claimed.state == "IN_FLIGHT" && claimed.attempts == 1)
                    val found = syntheticMemorySearchTextFixture(handle, "Kyoto", "PUBLIC").split('|', limit = 3)
                    check(found.size == 3 && found[0].isNotBlank() && found[1] == "Synthetic note: Synthetic preference: Kyoto" && found[2] == USER_ID)
                    check(preferences.edit().putString("memoryId", found[0]).putInt("pid", Process.myPid()).commit())
                    Log.i("SereaNativeDeath", "NATIVE_SAVED:$requestId:${Process.myPid()}")
                    Process.killProcess(Process.myPid())
                    error("Process termination unexpectedly returned")
                })
                worker.processOne(handle, "synthetic-native-first", 10L)
                error("Native fixture did not reach the pre-ack termination boundary")
            }
            "native-memory-verify" -> {
                val originalPid = preferences.getInt("pid", -1)
                val memoryId = checkNotNull(preferences.getString("memoryId", null))
                check(originalPid > 0 && originalPid != Process.myPid())
                val first = checkNotNull(dao.completedTurn(USER_ID))
                check(first.conversationId == conversationId && first.assistantMessageId == ASSISTANT_ID)
                check(first.state == "IN_FLIGHT" && first.attempts == 1)
                val history = ConversationRepository(dao, cipher)
                val messages = checkNotNull(history.get(conversationId)).messages
                check(messages.map { it.id } == listOf(USER_ID, ASSISTANT_ID))
                check(messages[0].text == "Synthetic preference: Kyoto")
                val recovered = checkNotNull(SyntheticMemoryOutboxWorker(database, cipher, clock = { 21L })
                    .processOne(handle, "synthetic-native-retry", 10L))
                val parts = recovered.split('|', limit = 3)
                check(parts.size == 3 && parts[1] == memoryId && parts[2] == "Synthetic note: Synthetic preference: Kyoto")
                val completed = checkNotNull(dao.completedTurn(USER_ID))
                check(completed.state == "COMPLETED" && completed.attempts == 2)
                check(syntheticMemorySearchTextFixture(handle, "Kyoto", "PUBLIC") == "$memoryId|Synthetic note: Synthetic preference: Kyoto|$USER_ID")
                core.close().get(20, TimeUnit.SECONDS)
                Log.i("SereaNativeDeath", "NATIVE_RECOVERED:$requestId:${Process.myPid()}")
            }
            else -> error("Unsupported synthetic native process-death phase")
        }
    }
}
