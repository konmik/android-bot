package com.zoffl.android.bot.settings

import android.util.AtomicFile
import io.mockk.EqMatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class FailingSettingsWrite(private val file: File) {
    var wrotePartialData = false
        private set
    private val pending = File(file.path + ".new")
    private var opened: FileOutputStream? = null

    fun install() {
        mockkConstructor(AtomicFile::class)
        every { constructedWith<AtomicFile>(EqMatcher(file)).startWrite() } answers {
            val stream = FileOutputStream(pending)
            opened = stream
            mockk<FileOutputStream> {
                every { write(any<ByteArray>()) } answers {
                    val bytes = firstArg<ByteArray>()
                    stream.write(bytes, 0, bytes.size / 2)
                    wrotePartialData = true
                    throw IOException("Storage full")
                }
                every { close() } answers { stream.close() }
            }
        }
        every { constructedWith<AtomicFile>(EqMatcher(file)).failWrite(any()) } answers {
            opened?.close()
            pending.delete()
            Unit
        }
    }

    fun uninstall() {
        unmockkConstructor(AtomicFile::class)
    }
}
