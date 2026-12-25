package com.zoffl.android.bot.stateful.chat

import android.net.Uri
import com.zoffl.android.bot.gateway.chat.CameraCaptures
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.chat.PreparedCameraCapture
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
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
