package com.zoffl.android.bot

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

fun withoutStylusHandwriting(): TestRule = TestRule { base, _ ->
    object : Statement() {
        override fun evaluate() {
            fun shell(command: String): String {
                val automation = InstrumentationRegistry.getInstrumentation()
                    .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
                    .bufferedReader().use { it.readText() }
            }
            val previous = shell("settings get secure stylus_handwriting_enabled").trim()
            try {
                shell("settings put secure stylus_handwriting_enabled 0")
                base.evaluate()
            } finally {
                if (previous == "null") shell("settings delete secure stylus_handwriting_enabled")
                else shell("settings put secure stylus_handwriting_enabled $previous")
            }
        }
    }
}
