package com.zoffl.mybot.settings

import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal class FailingSettingsWrite(private val file: File) : AtomicFile(file) {
    var wrotePartialData = false
        private set

    override fun startWrite(): FileOutputStream = object : FileOutputStream(File(file.path + ".new")) {
        override fun write(bytes: ByteArray) {
            super.write(bytes, 0, bytes.size / 2)
            wrotePartialData = true
            throw IOException("Storage full")
        }
    }
}
