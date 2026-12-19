package app.marvis.gateway.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class ConversationRepository(context: Context) {
    private val file = File(context.filesDir, "conversations.json")
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun load(): List<Conversation> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!file.exists()) return@withLock emptyList()
            runCatching {
                json.decodeFromString<List<Conversation>>(file.readText())
            }.getOrElse {
                file.renameTo(File(file.parentFile, "conversations-corrupted.json"))
                emptyList()
            }
        }
    }

    suspend fun save(conversations: List<Conversation>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val temporary = File(file.parentFile, "conversations.tmp")
            temporary.writeText(json.encodeToString(conversations))
            if (file.exists()) file.delete()
            temporary.renameTo(file)
        }
    }
}
