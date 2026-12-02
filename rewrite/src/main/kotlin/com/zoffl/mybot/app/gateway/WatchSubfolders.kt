package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.Result
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runInterruptible

fun watchSubfolders(folder: Path): Flow<Result<List<String>, String>> = flow {
    runInterruptible { folder.fileSystem.newWatchService() }.use { watchService ->
        folder.register(watchService, ENTRY_CREATE, ENTRY_DELETE)
        do {
            emit(Result.Success(listSubfolderNames(folder)))
            val key = runInterruptible { watchService.take() }
            key.pollEvents()
        } while (key.reset())
        emit(Result.Failure("Watched folder is no longer available."))
    }
}.catch { error ->
    currentCoroutineContext().ensureActive()
    emit(Result.Failure(error.message ?: "Could not read folders."))
}

private fun listSubfolderNames(folder: Path): List<String> =
    Files.newDirectoryStream(folder).use { entries ->
        entries.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
            .map { it.fileName.toString() }
    }
