package com.example.muzea.data.repository

import com.example.muzea.domain.model.Message

/**
 * Кэш сообщений по чатам в памяти процесса.
 *
 * [ChatRepository] создаётся заново на каждом экране, поэтому кэш внутри
 * репозитория не пережил бы переоткрытие чата. Общий объект позволяет
 * мгновенно показать переписку при повторном входе, пока свежие сообщения
 * догружаются в фоне. Хранит не больше [MAX_CHATS] последних чатов, чтобы
 * память не росла бесконечно.
 */
object ChatMessagesCache {

    private const val MAX_CHATS = 50

    private val messages = LinkedHashMap<String, List<Message>>()

    @Synchronized
    fun get(chatUuid: String): List<Message> = messages[chatUuid].orEmpty()

    @Synchronized
    fun has(chatUuid: String): Boolean = messages.containsKey(chatUuid)

    @Synchronized
    fun put(chatUuid: String, list: List<Message>) {
        // Один uuid — одна строка. Нужно после гонки эха и дельты: иначе
        // при повторном входе можно увидеть два одинаковых пузыря.
        val unique = LinkedHashMap<String, Message>(list.size)
        list.forEach { unique[it.messageUuid] = it }
        messages.remove(chatUuid)
        messages[chatUuid] = unique.values.toList()
        while (messages.size > MAX_CHATS) {
            val oldest = messages.keys.firstOrNull() ?: break
            messages.remove(oldest)
        }
    }

    /**
     * Дополняет кэш чата более старыми сообщениями (догрузка истории вверх).
     * Дубликаты по uuid отбрасываются, старые кладутся перед текущими, чтобы
     * при повторном входе вся загруженная история была на месте.
     */
    @Synchronized
    fun prependOlder(chatUuid: String, older: List<Message>) {
        val existing = messages[chatUuid].orEmpty()
        if (older.isEmpty()) return
        val known = existing.mapTo(HashSet()) { it.messageUuid }
        val merged = older.filter { it.messageUuid !in known } + existing
        put(chatUuid, merged)
    }

    /** Добавляет новые сообщения, заменяя уже известные по uuid. */
    @Synchronized
    fun appendNewer(chatUuid: String, newer: List<Message>) {
        if (newer.isEmpty()) return
        val existing = messages[chatUuid].orEmpty()
        val byUuid = LinkedHashMap<String, Message>()
        existing.forEach { byUuid[it.messageUuid] = it }
        newer.forEach { byUuid[it.messageUuid] = it }
        put(chatUuid, byUuid.values.sortedWith(compareBy(nullsLast()) { it.createdAt }))
    }

    /** Заменяет локальный пузырь серверным, не оставляя дублей. */
    @Synchronized
    fun replaceLocal(chatUuid: String, localUuid: String, serverMessage: Message) {
        val next = messages[chatUuid].orEmpty()
            .filterNot { it.messageUuid == localUuid || it.messageUuid == serverMessage.messageUuid } +
            serverMessage
        put(chatUuid, next.sortedWith(compareBy(nullsLast()) { it.createdAt }))
    }

    @Synchronized
    fun clear() {
        messages.clear()
    }
}
