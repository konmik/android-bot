-keep class com.zoffl.android.bot.AndroidComponentFactory { *; }
-keep class com.zoffl.android.bot.service.device.HiddenAppServer {
    public static void main(java.lang.String[]);
}
-keepclassmembers class io.github.muntashirakon.adb.PairingConnectionCtx {
    javax.net.ssl.SSLContext mSslContext;
}
-keep class org.conscrypt.** { *; }
-keep class com.jcraft.jsch.** { *; }
-dontwarn org.conscrypt.**
-dontwarn com.jcraft.jsch.**
-dontwarn sun.security.**
-dontwarn javax.naming.**
-dontwarn org.ietf.jgss.**
