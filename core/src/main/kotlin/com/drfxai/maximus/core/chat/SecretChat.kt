package com.drfxai.maximus.core.chat

import com.example.chat.CryptoE2ee
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * The Android Secret chat (app/.../chat/SecretChatManager) for Windows: an Atomic ID (the shared CryptoE2ee format),
 * local contacts with a self-destruct timer, and Nuke. Exactly as on Android, no authenticated peer transport is
 * integrated, so nothing is ever reported as sent; the store only keeps contacts, encrypted at rest by the caller.
 */
@Serializable
enum class EphemeralTimer(val seconds: Long) { OFF(0L), ONE_MINUTE(60L), FIVE_MINUTES(300L), ONE_HOUR(3600L), TWENTY_FOUR_HOURS(86400L) }

@Serializable
data class SecretConversation(
    val id: String = UUID.randomUUID().toString(),
    val peerAtomicId: String,
    val peerAlias: String = "",
    val ephemeralTimer: EphemeralTimer = EphemeralTimer.FIVE_MINUTES,
    val lastMessageText: String? = null,
    val lastMessageTime: Long = System.currentTimeMillis(),
)

@Serializable
data class SecretChatBook(val myAtomicId: String = "", val conversations: List<SecretConversation> = emptyList())

class SecretChatStore(private val load: () -> String?, private val save: (String?) -> Unit) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    var book: SecretChatBook = runCatching { load()?.let { json.decodeFromString(SecretChatBook.serializer(), it) } }.getOrNull() ?: SecretChatBook()
        private set

    init {
        if (!CryptoE2ee.isValidAtomicId(book.myAtomicId)) { book = book.copy(myAtomicId = CryptoE2ee.generateAtomicId()); persist() }
    }

    private fun persist() = save(json.encodeToString(SecretChatBook.serializer(), book))

    fun valid(peer: String): Boolean = CryptoE2ee.isValidAtomicId(peer)

    /** Opens (or reuses) the conversation with [peer]; null when the ID is not a valid Atomic ID or is our own. */
    fun open(peer: String, alias: String): SecretConversation? {
        if (!CryptoE2ee.isValidAtomicId(peer)) return null
        val id = CryptoE2ee.formatAtomicId(peer)
        if (id == CryptoE2ee.formatAtomicId(book.myAtomicId)) return null
        book.conversations.firstOrNull { it.peerAtomicId == id }?.let { return it }
        val c = SecretConversation(peerAtomicId = id, peerAlias = alias.trim().ifBlank { "Agent ${id.take(4)}" })
        book = book.copy(conversations = listOf(c) + book.conversations); persist()
        return c
    }

    fun setTimer(id: String, timer: EphemeralTimer) {
        book = book.copy(conversations = book.conversations.map { if (it.id == id) it.copy(ephemeralTimer = timer) else it }); persist()
    }

    fun delete(id: String) { book = book.copy(conversations = book.conversations.filter { it.id != id }); persist() }

    /** Removes every contact (Nuke; also Ghost Rider's panic lock). */
    fun nuke() { book = book.copy(conversations = emptyList()); persist() }

    /** A new Atomic ID, which also nukes every chat (as on Android). */
    fun regenerate(): String { book = SecretChatBook(CryptoE2ee.generateAtomicId()); persist(); return book.myAtomicId }

    /** No peer transport exists: a draft is never reported as sent. */
    fun send(@Suppress("UNUSED_PARAMETER") id: String, @Suppress("UNUSED_PARAMETER") text: String): Boolean = false
}
