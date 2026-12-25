package com.zoffl.android.bot.ui

import androidx.compose.runtime.Composable
import android.os.Bundle
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner

@Composable
fun viewModelArguments(arguments: Bundle.() -> Unit): CreationExtras {
    val owner = LocalViewModelStoreOwner.current as HasDefaultViewModelProviderFactory
    val defaults = owner.defaultViewModelCreationExtras
    return MutableCreationExtras(defaults).apply { set(DEFAULT_ARGS_KEY, Bundle().apply(arguments)) }
}
