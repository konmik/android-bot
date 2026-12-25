package com.zoffl.android.bot.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.rememberLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavMetadataKey
import androidx.navigation3.runtime.get
import androidx.navigation3.runtime.metadata
import androidx.navigation3.scene.OverlayScene
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope

private object OverlayKey : NavMetadataKey<Boolean>

private class DirectOverlayScene<T : Any>(
    override val key: Any,
    private val entry: NavEntry<T>,
    override val previousEntries: List<NavEntry<T>>,
    override val overlaidEntries: List<NavEntry<T>>,
) : OverlayScene<T> {
    override val entries: List<NavEntry<T>> = listOf(entry)

    override val content: @Composable () -> Unit = {
        val lifecycleOwner = rememberLifecycleOwner()
        CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
            entry.Content()
        }
    }

    private fun identity(): List<Any> = listOf(key, entry, previousEntries, overlaidEntries)

    override fun equals(other: Any?): Boolean =
        if (other is DirectOverlayScene<*>) identity() == other.identity() else false

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + entry.hashCode()
        result = 31 * result + previousEntries.hashCode()
        result = 31 * result + overlaidEntries.hashCode()
        return result
    }
}

private class DirectOverlaySceneStrategy<T : Any> : SceneStrategy<T> {
    override fun SceneStrategyScope<T>.calculateScene(entries: List<NavEntry<T>>): Scene<T>? {
        val lastEntry = entries.lastOrNull() ?: return null
        if (lastEntry.metadata[OverlayKey] != true) return null
        val previous = entries.dropLast(1)
        return DirectOverlayScene(lastEntry.contentKey, lastEntry, previous, previous)
    }
}

fun <T : Any> overlaySceneStrategy(): SceneStrategy<T> = DirectOverlaySceneStrategy()

fun overlayMetadata(): Map<String, Any> = metadata { put(OverlayKey, true) }
