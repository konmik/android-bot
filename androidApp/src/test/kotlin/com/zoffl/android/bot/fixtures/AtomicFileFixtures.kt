package com.zoffl.android.bot.fixtures

import android.util.AtomicFile
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

fun replaceAtomicFileWrites() {
    val rename = AtomicFile::class.java.getDeclaredMethod("rename", File::class.java, File::class.java)
        .apply { isAccessible = true }
    mockkStatic(AtomicFile::class)
    every { rename.invoke(null, any<File>(), any<File>()) } answers {
        Files.move(firstArg<File>().toPath(), secondArg<File>().toPath(), StandardCopyOption.REPLACE_EXISTING)
        null
    }
}

fun releaseAtomicFileMocks() {
    unmockkStatic(AtomicFile::class)
}
