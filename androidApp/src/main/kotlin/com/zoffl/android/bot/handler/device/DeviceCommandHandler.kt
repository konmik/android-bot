package com.zoffl.android.bot.handler.device

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.CoreAppEvent
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceProjectItem
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceSocketEvent
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.device.requestedIntentDisplay
import com.zoffl.android.bot.gateway.notifications.NotificationFailure
import com.zoffl.android.bot.gateway.notifications.UserNotifications
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.map
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class DeviceCommandHandler(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projects: ProjectChats,
    private val scheduleCommands: ScheduleCommandHandler,
    private val deviceControl: AndroidDeviceControl,
    private val hiddenApps: HiddenApps,
    private val analytics: AppAnalytics,
    private val socketGateway: DeviceSocketGateway,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val activeRequests = ConcurrentHashMap<String, Job>()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            socketGateway.events.collect(::handleSocketEvent)
        }
    }

    private fun handleSocketEvent(event: DeviceSocketEvent) {
        when (event) {
            is DeviceSocketEvent.RequestReceived -> startSocketRequest(event.sessionId, event.request)
            is DeviceSocketEvent.PeerDisconnected -> cancelSessionRequest(event.sessionId)
        }
    }

    private fun cancelSessionRequest(sessionId: String) {
        activeRequests.remove(sessionId)?.cancel()
    }

    private fun startSocketRequest(sessionId: String, request: IncomingDeviceRequest) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runAndReply(sessionId, request)
        }
        activeRequests[sessionId] = job
        job.start()
    }

    private suspend fun runAndReply(sessionId: String, request: IncomingDeviceRequest) {
        val currentJob = currentCoroutineContext()[Job]
        try {
            val outcome = executeSocketRequest(request)
            socketGateway.replyAndClose(sessionId, request.id, outcome)
        } finally {
            if (currentJob != null) activeRequests.remove(sessionId, currentJob)
        }
    }

    private suspend fun executeSocketRequest(request: IncomingDeviceRequest): Result<DeviceResult, DeviceError> = try {
        executeWithTimeout(request)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("failed", commandFailureMessage(error)))
    }

    private suspend fun executeWithTimeout(request: IncomingDeviceRequest): Result<DeviceResult, DeviceError> {
        val result = withTimeoutOrNull(request.timeoutMs.milliseconds) { execute(request) }
        currentCoroutineContext().ensureActive()
        return result ?: Result.Failure(DeviceError("timeout", "The device command timed out."))
    }

    private fun commandFailureMessage(error: Exception): String =
        error.message ?: "The device command failed."

    suspend fun execute(request: IncomingDeviceRequest): Result<DeviceResult, DeviceError> {
        currentCoroutineContext().ensureActive()
        return when (val op = request.operation) {
            IncomingDeviceOperation.Status -> deviceControl.ownerStatus(request.owner).map {
                DeviceResult.Status(it.connected, it.active, it.owned, it.stopped)
            }
            is IncomingDeviceOperation.Control ->
                deviceControl.executeStep(request.owner, op.step, requestedIntentDisplay(op.hidden), request.timeoutMs)
            is IncomingDeviceOperation.Batch ->
                deviceControl.executeBatch(request.owner, op.steps, request.timeoutMs).map(DeviceResult::BatchResults)
            is IncomingDeviceOperation.Authorized -> deviceControl.ownerContext(request.owner).flatMap { ctx ->
                executeAuthorized(request.id, request.owner, ctx.policy, ctx.cwd, op)
            }
        }
    }

    private suspend fun executeAuthorized(
        requestId: String,
        owner: String,
        policy: DisplayPolicy,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError> =
        executeProjectOperation(op)
            ?: executeUserOperation(requestId, owner, policy, cwd, op)
            ?: executeScheduleOperation(requestId, op)
            ?: executeReleaseOrInvalidOperation(owner, op)

    private suspend fun executeProjectOperation(op: IncomingDeviceOperation.Authorized): Result<DeviceResult, DeviceError>? = when (op) {
        IncomingDeviceOperation.ListProjects -> listProjects()
        else -> executeProjectMutation(op)
    }

    private suspend fun executeProjectMutation(op: IncomingDeviceOperation.Authorized): Result<DeviceResult, DeviceError>? = when (op) {
        is IncomingDeviceOperation.CreateProject -> createProject(op)
        is IncomingDeviceOperation.DeleteProject -> deleteProject(op)
        else -> null
    }

    private suspend fun executeUserOperation(
        requestId: String,
        owner: String,
        policy: DisplayPolicy,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? = when (op) {
        is IncomingDeviceOperation.Apps -> lookupApps(owner, policy, op)
        else -> executeUserConfigOrNotification(requestId, cwd, op)
    }

    private suspend fun executeUserConfigOrNotification(
        requestId: String,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? = when (op) {
        IncomingDeviceOperation.SearchConfig -> readSearchSettings()
        is IncomingDeviceOperation.Notification -> postNotification(requestId, op, cwd)
        else -> null
    }

    private suspend fun executeScheduleOperation(
        requestId: String,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? = when (op) {
        IncomingDeviceOperation.ScheduleStatus -> scheduleCommands.readStatus()
        IncomingDeviceOperation.ScheduleList -> scheduleCommands.list()
        else -> executeScheduleMutation(requestId, op)
    }

    private suspend fun executeScheduleMutation(
        requestId: String,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? = when (op) {
        is IncomingDeviceOperation.ScheduleAdd -> scheduleCommands.add(requestId, op)
        else -> executeScheduleRemovalOperation(op)
    }

    private suspend fun executeScheduleRemovalOperation(
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? = when (op) {
        is IncomingDeviceOperation.ScheduleCancel -> scheduleCommands.cancel(op.reference)
        is IncomingDeviceOperation.ScheduleDelete -> scheduleCommands.delete(op.reference)
        else -> null
    }

    private suspend fun executeReleaseOrInvalidOperation(
        owner: String,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError> = when (op) {
        is IncomingDeviceOperation.InvalidAuthorized -> Result.Failure(op.error)
        else -> releaseOwner(owner)
    }

    private suspend fun lookupApps(
        owner: String,
        policy: DisplayPolicy,
        op: IncomingDeviceOperation.Apps,
    ): Result<DeviceResult, DeviceError> = hiddenApps.lookup(owner, policy, op.query.orEmpty()).map { apps ->
        DeviceResult.Apps(if (op.limit != null) apps.take(op.limit) else apps)
    }

    private suspend fun listProjects(): Result<DeviceResult, DeviceError> = when (val result = projects.listProjects()) {
        is Result.Failure -> invalidArguments(result.error)
        is Result.Success -> Result.Success(DeviceResult.Projects(result.value.map(::toProjectItem)))
    }

    private suspend fun createProject(op: IncomingDeviceOperation.CreateProject): Result<DeviceResult, DeviceError> =
        when (val result = projects.create(op.name, op.folder)) {
            is Result.Failure -> invalidArguments(result.error)
            is Result.Success -> Result.Success(DeviceResult.ProjectCreated(toProjectItem(result.value)))
                .also { analytics.log(CoreAppEvent.BotCreated).handleFailure { log { it } } }
        }

    private suspend fun deleteProject(op: IncomingDeviceOperation.DeleteProject): Result<DeviceResult, DeviceError> =
        when (val result = projects.delete(op.folder)) {
            is Result.Failure -> invalidArguments(result.error)
            is Result.Success -> Result.Success(DeviceResult.ProjectDeleted(op.folder))
                .also { analytics.log(CoreAppEvent.BotDeleted).handleFailure { log { it } } }
        }

    private suspend fun releaseOwner(owner: String): Result<DeviceResult, DeviceError> {
        deviceControl.finish(owner)
        return Result.Success(DeviceResult.Released)
    }

    private suspend fun readSearchSettings(): Result<DeviceResult, DeviceError> {
        val selection = search.readDefaultEngine().getOrElse {
            return Result.Failure(when (it) {
                DefaultSearchEngineFailure.SettingsUnreadable -> DeviceError("search_failed", "Could not read search settings.")
                DefaultSearchEngineFailure.DefaultUnavailable -> DeviceError("search_not_configured", "Select a default search engine in Web search settings.")
            })
        }
        return Result.Success(DeviceResult.SearchConfig(selection.id, selection.apiKey))
    }

    private suspend fun postNotification(
        requestId: String,
        op: IncomingDeviceOperation.Notification,
        cwd: String?,
    ): Result<DeviceResult, DeviceError> {
        val projectFolder = resolveNotificationFolder(op.bot, cwd).getOrElse { return Result.Failure(it) }
        notifications.post(requestId, op.title, op.body, projectFolder).handleFailure {
            return Result.Failure(notificationError(it))
        }
        return Result.Success(DeviceResult.Posted)
    }

    private suspend fun resolveNotificationFolder(bot: String?, cwd: String?): Result<String?, DeviceError> =
        if (bot != null) requireExplicitBotFolder(bot) else findOriginProjectFolder(cwd)

    private suspend fun requireExplicitBotFolder(bot: String): Result<String?, DeviceError> {
        val exists = projects.hasProject(bot).getOrElse { return Result.Failure(DeviceError("notification_failed", it)) }
        return if (exists) Result.Success(bot) else Result.Failure(DeviceError("unknown_bot", "No bot has folder $bot."))
    }

    private suspend fun findOriginProjectFolder(cwd: String?): Result<String?, DeviceError> {
        val target = projectFolderFromCwd(cwd) ?: return Result.Success(null)
        val exists = projects.hasProject(target).getOrElse { return Result.Failure(DeviceError("notification_failed", it)) }
        return Result.Success(if (exists) target else null)
    }

    private fun projectFolderFromCwd(cwd: String?): String? {
        if (cwd == null || !cwd.startsWith("/projects/")) return null
        return cwd.removePrefix("/projects/").substringBefore('/')
    }

    private fun notificationError(failure: NotificationFailure): DeviceError = when (failure) {
        NotificationFailure.PermissionRequired -> DeviceError("permission_required", "Allow ${BuildConfig.APP_NAME} notifications in Android Settings.")
        is NotificationFailure.Failed -> DeviceError("notification_failed", failure.message)
    }

    private fun toProjectItem(project: Project) = DeviceProjectItem(project.folder, project.name, project.folder, projectCwd(project))

    private fun invalidArguments(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
}
