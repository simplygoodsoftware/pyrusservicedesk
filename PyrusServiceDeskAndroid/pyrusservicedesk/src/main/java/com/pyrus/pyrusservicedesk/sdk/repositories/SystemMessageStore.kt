package com.pyrus.pyrusservicedesk.sdk.repositories

import com.pyrus.pyrusservicedesk.sdk.data.TicketDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Keeps the operator response time messages from the last successful GetTickets response.
 * The server is the only source of truth: the message is shown while the ticket has one and hidden otherwise.
 * Messages are kept in memory only, so a stale value is never shown after the app restarts.
 */
internal class SystemMessageStore(
    private val idStore: IdStore
) {

    /**
     * Server ticket id -> operator response time message.
     */
    private val operatorTimeMessagesState: MutableStateFlow<Map<Long, String>> = MutableStateFlow(emptyMap())

    fun operatorTimeMessagesFlow(): StateFlow<Map<Long, String>> = operatorTimeMessagesState

    /**
     * @param ticketId local or server ticket id.
     */
    fun getOperatorTimeMessage(ticketId: Long): String? {
        val serverTicketId = idStore.getTicketServerId(ticketId) ?: ticketId
        return operatorTimeMessagesState.value[serverTicketId]
    }

    /**
     * GetTickets returns the full list of tickets, so the previous messages are replaced entirely:
     * a ticket without the field no longer has a message.
     */
    fun setOperatorTimeMessages(tickets: List<TicketDto>) {
        operatorTimeMessagesState.value = tickets
            .mapNotNull { ticket ->
                val message = ticket.operatorResponseTimeMessage
                if (message.isNullOrBlank()) null
                else ticket.ticketId to message
            }
            .toMap()
    }

}
