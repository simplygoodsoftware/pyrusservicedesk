package com.pyrus.pyrusservicedesk.sdk.repositories

import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import com.pyrus.pyrusservicedesk._ref.utils.log.PLog
import com.pyrus.pyrusservicedesk._ref.data.Attachment
import com.pyrus.pyrusservicedesk._ref.data.FullTicket
import com.pyrus.pyrusservicedesk._ref.data.multy_chat.Application
import com.pyrus.pyrusservicedesk._ref.data.multy_chat.Member
import com.pyrus.pyrusservicedesk._ref.data.multy_chat.TicketsInfo
import com.pyrus.pyrusservicedesk._ref.ui_domain.screens.search.SearchResult
import com.pyrus.pyrusservicedesk._ref.ui_domain.screens.ticket.adapter.fingerprints.Status
import com.pyrus.pyrusservicedesk._ref.utils.GetTicketsError
import com.pyrus.pyrusservicedesk._ref.utils.RequestUtils
import com.pyrus.pyrusservicedesk._ref.utils.Try
import com.pyrus.pyrusservicedesk._ref.utils.Try2
import com.pyrus.pyrusservicedesk._ref.utils.isFailed
import com.pyrus.pyrusservicedesk._ref.utils.isSuccess
import com.pyrus.pyrusservicedesk._ref.utils.toTry2
import com.pyrus.pyrusservicedesk.core.API_VERSION_1
import com.pyrus.pyrusservicedesk.core.API_VERSION_2
import com.pyrus.pyrusservicedesk.core.Account
import com.pyrus.pyrusservicedesk.core.getInstanceId
import com.pyrus.pyrusservicedesk.core.getUserId
import com.pyrus.pyrusservicedesk.core.getUsers
import com.pyrus.pyrusservicedesk.core.getVersion
import com.pyrus.pyrusservicedesk.sdk.FileResolver
import com.pyrus.pyrusservicedesk.sdk.data.intermediate.FileUploadResponseData
import com.pyrus.pyrusservicedesk.sdk.data.intermediate.TicketsDto
import com.pyrus.pyrusservicedesk.sdk.repositories.data_base.DatabaseMapper
import com.pyrus.pyrusservicedesk.sdk.repositories.data_base.data.support.TicketWithComments
import com.pyrus.pyrusservicedesk.sdk.sync.SyncRequest
import com.pyrus.pyrusservicedesk.sdk.sync.Synchronizer
import com.pyrus.pyrusservicedesk.sdk.sync.TicketCommandResultDto
import com.pyrus.pyrusservicedesk.sdk.web.UploadFileHook
import com.pyrus.pyrusservicedesk.sdk.web.retrofit.RemoteFileStore
import com.pyrus.pyrusservicedesk.sdk.web.retrofit.UploadCancelledException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import retrofit2.HttpException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap


internal class SdRepository(
    private val commandsStore: LocalCommandsStore,
    private val repositoryMapper: RepositoryMapper,
    private val fileResolver: FileResolver,
    private val remoteFileStore: RemoteFileStore,
    private val synchronizer: Synchronizer,
    private val ticketsStore: LocalTicketsStore,
    private val coroutineScope: CoroutineScope,
    private val accountStore: AccountStore,
    private val idStore: IdStore,
    private val systemMessageStore: SystemMessageStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO //only for test!!!
) {

    private val fileHooks = ConcurrentHashMap<Long, UploadFileHook>()

    init {
        coroutineScope.launch(ioDispatcher) {
            val initialCommands = commandsStore.getCommands()
                .filter { !it.command.isError }
                .mapNotNull(repositoryMapper::mapToSyncRequest)

            if (initialCommands.isNotEmpty()) {
                for (command in initialCommands) {
                    sendCommand(command)
                }
            }
        }
    }

    suspend fun sync() {
        Log.d("SdRepository", "ET sync() called -> syncData(Data, force=false)")
        PLog.d("SdRepository", "ET sync() called -> syncData(Data, force=false)")
        synchronizer.syncData(SyncRequest.Data, false)
    }

    fun getTicketsWithComments(): List<TicketWithComments> {
        return ticketsStore.getTicketsWithComments()
    }

    suspend fun getTicketsInfo(force: Boolean): Try<TicketsInfo> {
        val account = accountStore.getAccount()
        if (!force) {
            val applications = ticketsStore.getApplicationsWithTickets()
            if (applications.isNotEmpty()) {
                val tickets = repositoryMapper.mergeData(account, applications, commandsStore.getCommands())
                return Try.Success(tickets)
            }
        }

        val syncTry = synchronizer.syncData(SyncRequest.Data, force)
        if (!syncTry.isSuccess()) return syncTry
        val applications = ticketsStore.getApplicationsWithTickets()
        Log.d("SdRepository", "ET getTicketsInfo: force=$force syncOk=true applicationsWithTickets=${applications.size}")
        PLog.d("SdRepository", "ET getTicketsInfo: force=$force syncOk=true applicationsWithTickets=${applications.size}")

        val tickets = repositoryMapper.mergeData(account, applications, commandsStore.getCommands())
        return Try.Success(tickets)
    }

    fun getTicketsInfoFlow(): Flow<TicketsInfo> = combine(
        accountStore.accountStateFlow(),
        ticketsStore.getApplicationsWithTicketsFlow(),
        commandsStore.getCommandsFlow(),
    ) { account, applications, commands ->
        repositoryMapper.mergeData(account, applications, commands)
    }

    suspend fun getFeed(userId: String, ticketId: Long, force: Boolean): Try2<FullTicket, GetTicketsError> {
        val account = accountStore.getAccount()
        val serverId = idStore.getTicketServerId(ticketId) ?: ticketId
        Log.d("SdRepository", "ET getFeed: userId=$userId ticketId=$ticketId -> serverId=$serverId force=$force version=${account.getVersion()} localTickets=${ticketsStore.getTickets().size}")
        PLog.d("SdRepository", "ET getFeed: userId=$userId ticketId=$ticketId -> serverId=$serverId force=$force version=${account.getVersion()} localTickets=${ticketsStore.getTickets().size}")
        val orgLogoUrl = getOrgLogoUrl(userId, account)
        val welcomeMessage = getWelcomeMessage(userId, account)

        if (serverId <= 0 && (account.getVersion() == API_VERSION_1 || account.getVersion() == API_VERSION_2)) {
            val ticket = getSingleTicketAndUpdateServerId(serverId, account, userId, orgLogoUrl, ticketId, welcomeMessage)
            ticket?.let { return Try2.Success(ticket) }
        }

        if (serverId <= 0) {
            val commands = commandsStore.getCommands(serverId)
            val firstCommand = commands.firstOrNull()
            val ticket = if (firstCommand != null) {
                repositoryMapper.mapToFullTicket(
                    ticketId = firstCommand.command.ticketId!!,
                    userId = firstCommand.command.userId ?: account.getInstanceId(),
                    addCommentCommands = commands,
                    orgLogoUrl = orgLogoUrl,
                    welcomeMessage = welcomeMessage
                )
            }
            else {
                FullTicket(
                    subject = "",
                    comments = emptyList(),
                    showRating = false,
                    showRatingText = null,
                    userId = userId,
                    ticketId = ticketId,
                    orgLogoUrl = orgLogoUrl,
                    isActive = true,
                    isRead = true,
                    ratingSettings = null,
                    welcomeMessage = null,
                    operatorTimeMessage = null,
                )
            }
            Log.d("SdRepository", "ET getFeed: serverId<=0 branch -> returning ticket comments=${ticket.comments.size} (EMPTY placeholder if 0; NO network sync happens in this branch)")
            PLog.d("SdRepository", "ET getFeed: serverId<=0 branch -> comments=${ticket.comments.size} localCommands=${commands.size} (NO sync in this branch)")
            return Try2.Success(ticket)
        }

        val application = ticketsStore.getApplications().find { account.getUsers().find { user -> user.userId == userId }?.appId == it.appId }
        val ratingSettings = application?.ratingSettings

        if (!force) {
            val localTickets = ticketsStore.getTicketsWithComments()
            val localTicket = ticketsStore.getTicketWithComments(serverId)
            val commands = commandsStore.getCommands(serverId)
            if (localTicket != null) {
                val ticket = repositoryMapper.mergeTicket(
                    account,
                    userId,
                    localTicket,
                    commands,
                    orgLogoUrl,
                    ratingSettings,
                    welcomeMessage,
                    systemMessageStore.getOperatorTimeMessage(localTicket.ticket.ticketId),
                )
                if (account.getVersion() == API_VERSION_1 || account.getVersion() == API_VERSION_2) {
                    val singleTicket = repositoryMapper.mapToSingleTicket(
                        ticketsList = localTickets,
                        lastTicket = ticket,
                        account = account,
                        userId = userId,
                        commands = commands,
                    )
                    return Try.Success(singleTicket).toTry2()
                }
                return Try.Success(ticket).toTry2()
            }
        }

        val syncTry = synchronizer.syncData(SyncRequest.Data, force).checkResponse(userId)
        if (syncTry.isFailed()) return syncTry

        if (account.getVersion() == API_VERSION_1 || account.getVersion() == API_VERSION_2) {
            val ticket = getSingleTicketAndUpdateServerId(serverId, account, userId, orgLogoUrl, ticketId, welcomeMessage)
            ticket?.let { return Try2.Success(ticket) }
        }

        val localTicket = ticketsStore.getTicketWithComments(serverId)
            ?: return Try2.Failure(GetTicketsError.NoDataFound)

        val commands = commandsStore.getCommands(serverId)
        val operatorTimeMessage = systemMessageStore.getOperatorTimeMessage(localTicket.ticket.ticketId)
        val ticket = repositoryMapper.mergeTicket(account, userId, localTicket, commands, orgLogoUrl, ratingSettings, welcomeMessage, operatorTimeMessage)
        return Try2.Success(ticket)
    }

    private fun getSingleTicketAndUpdateServerId(
        serverId: Long,
        account: Account,
        userId: String,
        orgLogoUrl: String?,
        ticketId: Long,
        welcomeMessage: String?,
    ): FullTicket? {
        val lastServerTicket = getLastServerTicket(serverId, account, userId, orgLogoUrl)
        val commands = commandsStore.getCommands(serverId)
        lastServerTicket?.let {
            val serverTicketWithWelcome = lastServerTicket.copy(welcomeMessage = welcomeMessage)
            val ticket = repositoryMapper.mapToSingleTicket(
                ticketsList = ticketsStore.getTicketsWithComments(),
                commands = commands,
                lastTicket = serverTicketWithWelcome,
                account = account,
                userId = account.getUserId() ?: account.getInstanceId(),
            )
            if (idStore.getTicketServerId(ticket.ticketId) == null) {
                idStore.addTicketIdPair(ticketId, ticket.ticketId)
            }
            return ticket.withOperatorTimeMessage()
        }
        return null
    }

    private fun getLastServerTicket(
        serverId: Long,
        account: Account,
        userId: String,
        orgLogoUrl: String?,
    ): FullTicket? {
        val id = ticketsStore.getTickets().lastOrNull()?.ticketId ?: run {
            Log.d("SdRepository", "ET getLastServerTicket: NO local tickets -> null (feed can't render server ticket, empty screen)")
            PLog.d("SdRepository", "ET getLastServerTicket: NO local tickets -> null")
            return null
        }
        val localTicket = ticketsStore.getTicketWithComments(id) ?: return null
        val commands = commandsStore.getCommands(serverId)
        val application = ticketsStore.getApplications().find { account.getUsers().find { user -> user.userId == userId }?.appId == it.appId }
        val ratingSettings = application?.ratingSettings
        val welcomeMessage = application?.welcomeMessage
        return repositoryMapper.mergeTicket(account, userId, localTicket, commands, orgLogoUrl, ratingSettings, welcomeMessage)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun getFeedFlowByTicketIdFlow(user: UserInternal, ticketIdFlow: Flow<Long>): Flow<FullTicket?> {
        return ticketIdFlow
            .distinctUntilChanged()
            .flatMapLatest { ticketId ->
                getFeedFlow(user, ticketId)
            }
    }

    fun getFeedFlow(user: UserInternal, ticketId: Long): Flow<FullTicket?> {
        val feedFlow = combine(
            accountStore.accountStateFlow(),
            ticketsStore.getTicketWithCommentsFlow(ticketId),
            commandsStore.getCommandsFlow(ticketId),
            ticketsStore.getApplicationsFlow(),
        ) { account, ticketEntity, commands, applications ->

            val ticketsList = ticketsStore.getTicketsWithComments()
            val orgLogoUrl = getOrgLogoUrl(user.userId, account)
            val application = applications.find { account.getUsers().find { u -> u.userId == user.userId }?.appId == it.appId }
            val ratingSettings = application?.ratingSettings
            val welcomeMessage = application?.welcomeMessage

             val feed: FullTicket? = if (ticketEntity != null) {
                 if ((account.getVersion() == API_VERSION_1
                         || account.getVersion() == API_VERSION_2)
                     && ticketsList.isNotEmpty()
                 ) {
                     val userId = account.getUserId() ?: account.getInstanceId()
                     val lastServerTicket = getLastServerTicket(ticketId, account, userId, orgLogoUrl)
                     lastServerTicket?.let {
                         repositoryMapper.mapToSingleTicket(
                             ticketsList = ticketsList,
                             commands = commands,
                             lastTicket = lastServerTicket,
                             account = account,
                             userId = account.getUserId() ?: account.getInstanceId(),
                         )
                     }
                 }
                 else {
                     repositoryMapper.mergeTicket(
                         account,
                         ticketEntity.ticket.userId,
                         ticketEntity,
                         commands,
                         orgLogoUrl,
                         ratingSettings,
                         welcomeMessage,
                     )
                 }
             }
            else {
                val firstCommand = commands.firstOrNull()
                if (firstCommand != null) {
                    repositoryMapper.mapToFullTicket(
                        ticketId = firstCommand.command.ticketId!!,
                        userId = firstCommand.command.userId ?: account.getInstanceId(),
                        addCommentCommands = commands,
                        orgLogoUrl = orgLogoUrl,
                        welcomeMessage = welcomeMessage,
                    )
                }
                else {
                    FullTicket(
                        subject = "",
                        comments = emptyList(),
                        showRating = false,
                        showRatingText = null,
                        userId = user.userId,
                        ticketId = ticketId,
                        orgLogoUrl = orgLogoUrl,
                        isActive = true,
                        isRead = true,
                        ratingSettings = null,
                        welcomeMessage = welcomeMessage,
                        operatorTimeMessage = null,
                    )
                }
            }

            PLog.d("SdRepository", "ET getFeedFlow RESULT: ticketId=$ticketId comments=${feed?.comments?.size ?: -1} ticketsInStore=${ticketsList.size} (comments=0 & tickets>0 -> thread not downloaded; -1 -> null/empty screen)")
            // A local placeholder can have a server ID before its ticket arrives in Room.
            feed to (ticketEntity != null)
        }

        return feedFlow.combine(systemMessageStore.operatorTimeMessagesFlow()) { (feed, hasServerTicket), _ ->
            if (hasServerTicket) feed?.withOperatorTimeMessage() else feed
        }.distinctUntilChanged()
    }

    private fun FullTicket.withOperatorTimeMessage(): FullTicket {
        if (!isActive) return this
        return copy(operatorTimeMessage = systemMessageStore.getOperatorTimeMessage(ticketId))
    }

    fun addTextComment(user: UserInternal, ticketId: Long, textBody: String) = coroutineScope.launch(ioDispatcher) {
        val serverTicketId = idStore.getTicketServerId(ticketId) ?: ticketId
        val instanceId = accountStore.getAccount().getInstanceId()
        val command: SyncRequest.Command.CreateComment = commandsStore.addTextCommand(user, serverTicketId, textBody, instanceId)
        sendCommand(command)
    }

    fun addAttachComment(user: UserInternal, ticketId: Long, fileUri: Uri) = coroutineScope.launch(ioDispatcher) {

        val fileData = fileResolver.getFileData(fileUri) ?: return@launch

        val serverTicketId = idStore.getTicketServerId(ticketId) ?: ticketId
        val instanceId = accountStore.getAccount().getInstanceId()
        val commandEntity = commandsStore.addAttachmentCommand(user, serverTicketId, fileData, instanceId)

        val command = repositoryMapper.mapToSyncRequest(commandEntity) ?: return@launch
        sendCommand(command)
    }

    fun addRatingComment(user: UserInternal, ticketId: Long, rating: Int?, ratingComment: String?) = coroutineScope.launch(ioDispatcher) {
        val serverTicketId = idStore.getTicketServerId(ticketId) ?: ticketId
        val instanceId = accountStore.getAccount().getInstanceId()
        val command = commandsStore.addRatingCommand(user, serverTicketId, rating, ratingComment, instanceId)
        sendCommand(command)
    }

    fun readTicket(user: UserInternal, ticketId: Long) = coroutineScope.launch(ioDispatcher) {
        if (ticketId <= 0) return@launch
        val serverTicketId = idStore.getTicketServerId(ticketId) ?: ticketId
        val instanceId = accountStore.getAccount().getInstanceId()
        val command = commandsStore.addReadCommand(user, serverTicketId, instanceId)
        val syncTry = synchronizer.syncCommand(command)
        if (syncTry.isSuccess()) {
            commandsStore.removeCommand(command.commandId)
        }
    }

    /**
     * Registers the given push [token].
     * @param token if null push notifications stop.
     * @param tokenType cloud messaging type.
     */
    suspend fun setPushToken(user: UserInternal, token: String, tokenType: String): Try<TicketCommandResultDto> {
        val instanceId = accountStore.getAccount().getInstanceId()
        val command = commandsStore.createPushTokenCommand(user, token, tokenType, instanceId)
        return synchronizer.addCommand(command)
    }

    fun retryAddComment(user: UserInternal, localId: Long) = coroutineScope.launch(ioDispatcher) {
        val commandEntity = commandsStore.getCommand(localId) ?: return@launch
        val command = repositoryMapper.mapToSyncRequest(commandEntity) ?: return@launch
        val instanceId = accountStore.getAccount().getInstanceId()
        val account = accountStore.getAccount()
        commandsStore.addOrUpdatePendingCommand(repositoryMapper.mapToCommandEntity(false, command, instanceId))

        if (command is SyncRequest.Command.CreateComment) {
            val serverTicketId = idStore.getTicketServerId(command.ticketId) ?: command.ticketId
            val userId = if (command.userId == account.getInstanceId()) null else command.userId
            sendCommand(command.copy(ticketId = serverTicketId, userId = userId))
        }
        else {
            sendCommand(command)
        }
    }

    fun removeCommand(localId: Long) {
        commandsStore.removeCommand(localId)
    }

    fun cancelUploadFile(commandId: Long, attachmentId: Long) {
        removeCommand(commandId)

        val hook = fileHooks.remove(attachmentId)
        PLog.d(TAG, "cancelUploadFile: localId: $commandId, attachmentId: $attachmentId, " +
            "uploading has started: ${hook != null}")

        if (hook != null) {
            hook.cancelUploading()
            remoteFileStore.cancelUploading(hook)
        }
    }

    suspend fun searchTickets(text: String, limit: Int): List<SearchResult> {
        val account = accountStore.getAccount()
        val tickets = ticketsStore.searchTickets(text, limit).mapNotNull {
            repositoryMapper.mapToSearchResult(account, it)
        }
        val localCommands = commandsStore.searchComments(text, limit).mapNotNull {
            repositoryMapper.mapToSearchResult(account, it)
        }

        val result = tickets + localCommands
        return result.distinctBy { it.commentId }.sortedByDescending { it.creationTime }
    }

    /**
     * The command is removed from the store when the user cancels the uploading of its file or
     * deletes the comment. Everything that is still being finished in the background must not add
     * such a command back, otherwise the comment returns to the chat and hangs in the uploading
     * state forever.
     */
    private fun isCommandRemoved(localId: Long): Boolean = !commandsStore.hasCommand(localId)

    private suspend fun sendCommand(command: SyncRequest.Command) {
        val sendFilesTry = sendAttachments(command)
        if (!sendFilesTry.isSuccess()) return
        if (isCommandRemoved(command.localId)) {
            PLog.d(TAG, "sendCommand: localId: ${command.localId} has been removed, it is not sent")
            return
        }
        syncCommand(sendFilesTry.value)
    }

    private suspend fun sendAttachments(command: SyncRequest.Command): Try<SyncRequest.Command> {
        if (command !is SyncRequest.Command.CreateComment) return Try.Success(command)
        val attachments = command.attachments?.filter { it.guid == null }//
        if (attachments.isNullOrEmpty()) return Try.Success(command)

        var resultAttachments: List<Attachment> = attachments

        fun updateAttachment(isError: Boolean, attachment: Attachment) {
            resultAttachments = resultAttachments.map {
                if (it.id == attachment.id) attachment
                else it
            }

            if (isCommandRemoved(command.localId)) {
                PLog.d(TAG, "updateAttachment: localId: ${command.localId} has been removed, it is not saved")
                return
            }

            val newCommand = command.copy(attachments = attachments)
            val instanceId = accountStore.getAccount().getInstanceId()
            commandsStore.addOrUpdatePendingCommand(repositoryMapper.mapToCommandEntity(isError, newCommand, instanceId))
        }

        PLog.d(TAG, "sendAttachments: localId: ${command.localId}, attachments to upload: ${attachments.size}")

        for (attachment in attachments) {
            if (isCommandRemoved(command.localId)) {
                PLog.d(TAG, "sendAttachments: localId: ${command.localId} has been removed, " +
                    "attachment ${attachment.id} is not uploaded")
                return Try.Failure(UploadCancelledException())
            }

            PLog.d(TAG, "sendAttachments: attachment ${attachment.id} (${attachment.name}, " +
                "${attachment.bytesSize} bytes) uploading is started")

            val uploadTry = sendAttachment(attachment) { progress ->
                val newAttachment = attachment.copy(progress = progress)
                updateAttachment(isError = false, attachment = newAttachment)
            }
            when(uploadTry) {
                is Try.Failure -> {
                    PLog.e(TAG, "sendAttachments: attachment ${attachment.id} uploading is failed: ${uploadTry.error}")
                    val newAttachment = attachment.copy(status = Status.Error, progress = null)
                    updateAttachment(isError = true, attachment = newAttachment)
                    return uploadTry
                }
                is Try.Success -> {
                    PLog.d(TAG, "sendAttachments: attachment ${attachment.id} is uploaded, guid: ${uploadTry.value.guid}")
                    val newAttachment = attachment.copy(
                        guid = uploadTry.value.guid,
                        status = Status.Completed,
                        progress = null,
                    )
                    updateAttachment(isError = false, attachment = newAttachment)
                }
            }
        }
        return Try.Success(command.copy(attachments = resultAttachments))
    }

    fun getApplications(): List<Application> {
        return ticketsStore.getApplications().map(DatabaseMapper::mapToApplication)
    }

    fun getMembers(userId: String): List<Member> {
        return ticketsStore.getMembersByUserId(userId).map(DatabaseMapper::mapToMember)
    }

    private fun getOrgLogoUrl(userId: String, account: Account): String? {
        val appId = account.getUsers().find { it.userId == userId }?.appId ?: return null
        val applications = ticketsStore.getApplications()
        val orgLogoUrl = applications.find { it.appId == appId }?.orgLogoUrl ?: return null
        return RequestUtils.getOrganisationLogoUrl(orgLogoUrl, account.domain)
    }

    private fun getWelcomeMessage(userId: String, account: Account): String? {
        val appId = account.getUsers().find { it.userId == userId }?.appId ?: return null
        val applications = ticketsStore.getApplications()
        return applications.find { it.appId == appId }?.welcomeMessage
    }

    private suspend fun sendAttachment(
        attachment: Attachment,
        progressListener: (Int) -> Unit,
    ): Try<FileUploadResponseData> {
        val file = attachment.uri.toFile()
        val hook = UploadFileHook()
        fileHooks[attachment.id] = hook

        val uploadTry = remoteFileStore.uploadFile(file, hook, progressListener)

        fileHooks.remove(attachment.id)
        return uploadTry
    }

    private suspend fun syncCommand(command: SyncRequest.Command) {
        val syncTry = synchronizer.syncCommand(command)

        if (syncTry.isSuccess()) {
            commandsStore.removeCommand(command.commandId)
            return
        }

        if (isCommandRemoved(command.localId)) {
            PLog.d(TAG, "syncCommand: localId: ${command.localId} has been removed, it is not saved")
            return
        }

        val instanceId = accountStore.getAccount().getInstanceId()
        val errorEntity = repositoryMapper.mapToCommandEntity(true, command, instanceId)
        commandsStore.addOrUpdatePendingCommand(errorEntity)
    }

    private fun Try<TicketsDto>.checkResponse(userId: String): Try2<TicketsDto, GetTicketsError> {
        if (!this.isSuccess()) {
            return this.toTry2 {
                when (error) {
                    is UnknownHostException,
                    is HttpException,
                    is InterruptedIOException,
                        -> GetTicketsError.ConnectionError
                    else -> GetTicketsError.ServiceError(
                        error.javaClass.simpleName,
                        error.message ?: "Cannot get stacktrace"
                    )
                }
            }
        }

        val tickets: TicketsDto = this.value

        if (tickets.authorAccessDenied?.find { it == userId } != null) {
            return Try2.Failure(GetTicketsError.AuthorAccessDenied)
        }

        val res = Try.Success(tickets)
        return res.toTry2()
    }

    private companion object {
        const val TAG = "SdRepository"
    }

}