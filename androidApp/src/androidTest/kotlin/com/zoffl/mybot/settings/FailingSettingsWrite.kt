package com.zoffl.mybot.settings

import io.mockk.mockk
import io.mockk.every
import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class FailingSettingsWrite(private val file: File) {
    var wrotePartialData = false
        private set
    private val pending = File(file.path + ".new")
    private var opened: FileOutputStream? = null
    val atomicFile = mockk<AtomicFile> {
        every { baseFile } returns file
        every { startWrite() } answers {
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
        every { failWrite(any()) } answers {
            opened?.close()
            pending.delete()
            Unit
        }
    }
}
