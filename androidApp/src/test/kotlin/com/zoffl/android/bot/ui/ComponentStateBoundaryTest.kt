package com.zoffl.android.bot.ui

import androidx.lifecycle.ViewModel
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.search.SearchPreferences
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import androidx.navigation3.runtime.NavKey
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import org.junit.Assert.assertTrue
import org.junit.Test

class ComponentStateBoundaryTest {
    @Test
    fun sharedStateContainsOnlyDomainData() {
        val visited = mutableSetOf<Type>()
        val violations = mutableListOf<String>()
        fun visit(type: Type, path: String) {
            if (!visited.add(type)) return
            when (type) {
                is ParameterizedType -> {
                    visit(type.rawType, path)
                    type.actualTypeArguments.forEach { visit(it, path) }
                }
                is GenericArrayType -> visit(type.genericComponentType, path)
                is WildcardType -> (type.upperBounds + type.lowerBounds).forEach { visit(it, path) }
                is TypeVariable<*> -> type.bounds.forEach { visit(it, path) }
                is Class<*> -> {
                    if (ViewModel::class.java.isAssignableFrom(type) || NavKey::class.java.isAssignableFrom(type) ||
                        type.name.startsWith("com.zoffl.android.bot.ui.")) {
                        violations += "$path contains ${type.name}"
                        return
                    }
                    if (type.isArray) {
                        type.componentType?.let { visit(it, path) }
                    } else if (type.name.startsWith("com.zoffl.android.bot.") && !type.isEnum) {
                        type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }.forEach {
                            visit(it.genericType, "$path.${it.name}")
                        }
                    }
                }
            }
        }
        listOf(ProviderSessionState::class.java, SearchPreferences::class.java, DeviceControlState::class.java,
            ScreenCredentialState::class.java, ProjectChatsState::class.java, ProjectsState::class.java).forEach {
            visit(it, it.simpleName)
        }
        assertTrue(
            "Keep routes in NavBackStack and screen UI state in its owning ViewModel. " +
                "Component state may contain domain data only.\n" + violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }
}
