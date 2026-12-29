-keep class com.zoffl.android.bot.AndroidComponentFactory { *; }
-keep class com.zoffl.android.bot.service.device.HiddenAppServer {
    public static void main(java.lang.String[]);
}
-keepclassmembers class io.github.muntashirakon.adb.PairingConnectionCtx {
    javax.net.ssl.SSLContext mSslContext;
}
-keep class * extends com.jcraft.jsch.KeyExchange { <init>(); }
-keep class * extends com.jcraft.jsch.UserAuth { <init>(); }
-keep class * implements com.jcraft.jsch.Cipher { <init>(); }
-keep class * implements com.jcraft.jsch.MAC { <init>(); }
-keep class * implements com.jcraft.jsch.Signature { <init>(); }
-keep class * implements com.jcraft.jsch.DH { <init>(); }
-keep class * implements com.jcraft.jsch.ECDH { <init>(); }
-keep class * implements com.jcraft.jsch.XDH { <init>(); }
-keep class * implements com.jcraft.jsch.KEM { <init>(); }
-keep class * implements com.jcraft.jsch.HASH { <init>(); }
-keep class * implements com.jcraft.jsch.Random { <init>(); }
-keep class * implements com.jcraft.jsch.PBKDF { <init>(); }
-keep class * implements com.jcraft.jsch.KDF { <init>(); }
-keep class * implements com.jcraft.jsch.KeyPairGenRSA { <init>(); }
-keep class * implements com.jcraft.jsch.KeyPairGenDSA { <init>(); }
-keep class * implements com.jcraft.jsch.KeyPairGenECDSA { <init>(); }
-keep class * implements com.jcraft.jsch.KeyPairGenEdDSA { <init>(); }
-keep class * implements com.jcraft.jsch.Compression { <init>(); }
-keep class * implements com.jcraft.jsch.GSSContext { <init>(); }
-dontwarn org.conscrypt.**
-dontwarn com.jcraft.jsch.**
-dontwarn sun.security.**
-dontwarn javax.naming.**
-dontwarn org.ietf.jgss.**
