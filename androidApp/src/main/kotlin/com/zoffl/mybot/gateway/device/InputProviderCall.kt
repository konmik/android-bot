package com.zoffl.mybot.gateway.device

import android.app.ActivityManager
import android.content.AttributionSource
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.zoffl.mybot.result.Result

fun callInputProvider(uri: Uri, method: String, arg: String?, extras: Bundle): Result<Bundle?, DeviceError> {
    try {
        val authority = uri.authority
        val userId = Process.myUid() / 100000
        val token = Binder()
        val managerInterface = Class.forName("android.app.IActivityManager")
        val manager = ActivityManager::class.java.getMethod("getService").invoke(null)
        val holder = managerInterface.getMethod("getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
            .invoke(manager, authority, userId, token, "mybot-input")
            ?: return Result.Failure(DeviceError("adb_failed", "Input provider is unavailable."))
        try {
            val provider = holder.javaClass.getField("provider").get(holder)
            val result = Class.forName("android.content.IContentProvider").getMethod("call", AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java)
                .invoke(provider, AttributionSource.Builder(2000).setPackageName("com.android.shell").build(), authority, method, arg, extras) as Bundle?
            if (result?.containsKey("error") == true) {
                val message = result.getString("error") ?: "action_failed"
                val code = if (message.matches(Regex("[a-z_]+"))) message else "adb_failed"
                return Result.Failure(DeviceError(code, message))
            }
            return Result.Success(result)
        } finally {
            managerInterface.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType)
                .invoke(manager, authority, token, userId)
        }
    } catch (error: Exception) {
        return Result.Failure(DeviceError("adb_failed", error.message ?: "Input provider is unavailable."))
    }
}
