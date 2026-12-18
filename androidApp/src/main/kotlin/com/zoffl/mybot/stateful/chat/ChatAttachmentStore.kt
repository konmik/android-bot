package com.zoffl.mybot.stateful.chat

import android.net.Uri
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class ChatAttachmentStore(
    private val registry: ProjectSessionRegistry,
    private val projectLock: ProjectLock,
    private val store: ProjectStore,
    private val images: StoredChatImages,
    private val cameraCaptures: CameraCaptures,
) {
    suspend fun createCameraCapture(): Result<PreparedCameraCapture, String> = cameraCaptures.create()

    suspend fun discardCameraCapture(id: String) = cameraCaptures.discard(id)

    fun releaseCameraCapture(id: String) = cameraCaptures.release(id)

    suspend fun importAttachment(cwd: String, uri: Uri): Result<ChatImage, String> {
        val sessionState = registry.state.value.sessions[cwd]
            ?: return Result.Failure("The conversation is unavailable.")
        if (sessionState.availability != SessionAvailability.Open) return Result.Failure("The conversation is unavailable.")
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            val sessionId = store.ensureSessionIdForCwd(cwd).getOrElse { return Result.Failure(it) }
            images.import(sessionId, uri)
        } finally {
            projectLock.releaseProjectChange(reservation)
        }
    }

    suspend fun importCameraCapture(cwd: String, id: String): Result<ChatImage, String> {
        val uri = cameraCaptures.capturedImage(id)
        return try {
            importAttachment(cwd, uri)
        } finally {
            withContext(NonCancellable) { cameraCaptures.discard(id) }
        }
    }
}
