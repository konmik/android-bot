package com.zoffl.android.bot.gateway.device

import android.view.WindowManager

data class InputWindowCandidate(
    val index: Int,
    val displayId: Int,
    val visible: Boolean,
    val focusable: Boolean,
    val layoutParamsType: Int,
    val hasToken: Boolean,
    val ownerUid: Int,
    val packageName: String?,
)

fun selectTopmostInputWindowIndex(
    windows: List<InputWindowCandidate>,
    displayId: Int,
    packageName: String,
    uid: Int,
): Int? {
    for (window in windows) {
        if (!isCandidateInputWindow(window, displayId)) continue
        return if (matchesWindowOwner(window, packageName, uid)) window.index else null
    }
    return null
}

private fun isCandidateInputWindow(window: InputWindowCandidate, displayId: Int): Boolean =
    isVisibleOnDisplay(window, displayId) && isSelectableWindowType(window.layoutParamsType) && window.hasToken

private fun isVisibleOnDisplay(window: InputWindowCandidate, displayId: Int): Boolean =
    (window.displayId == displayId) and window.visible and window.focusable

private fun isSelectableWindowType(type: Int): Boolean =
    isApplicationWindowType(type) || isSubWindowType(type)

private fun isApplicationWindowType(type: Int): Boolean =
    (type >= WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW) and
        (type <= WindowManager.LayoutParams.LAST_APPLICATION_WINDOW)

private fun isSubWindowType(type: Int): Boolean =
    (type >= WindowManager.LayoutParams.FIRST_SUB_WINDOW) and
        (type <= WindowManager.LayoutParams.LAST_SUB_WINDOW)

private fun matchesWindowOwner(window: InputWindowCandidate, packageName: String, uid: Int): Boolean =
    (window.ownerUid == uid) and (packageName == window.packageName)
