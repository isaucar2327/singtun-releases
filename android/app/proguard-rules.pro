# Keep gomobile & libbox JNI/Go bridges intact
-keep class io.nekohasekai.libbox.** { *; }
-dontwarn io.nekohasekai.libbox.**
-keep class go.** { *; }
-dontwarn go.**

# Keep all implementations of libbox callbacks & iterators
-keep class * implements io.nekohasekai.libbox.PlatformInterface { *; }
-keep class * implements io.nekohasekai.libbox.LocalDNSTransport { *; }
-keep class * implements io.nekohasekai.libbox.CommandServerHandler { *; }
-keep class * implements io.nekohasekai.libbox.CommandClientHandler { *; }
-keep class * implements io.nekohasekai.libbox.StringIterator { *; }
-keep class * implements io.nekohasekai.libbox.NetworkInterfaceIterator { *; }
-keep class * implements io.nekohasekai.libbox.InterfaceUpdateListener { *; }
-keep class * implements io.nekohasekai.libbox.LogIterator { *; }
-keep class * implements io.nekohasekai.libbox.OutboundGroupIterator { *; }
-keep class * implements io.nekohasekai.libbox.OutboundGroupItemIterator { *; }
-keep class * implements io.nekohasekai.libbox.RoutePrefixIterator { *; }
-keep class * implements io.nekohasekai.libbox.Int32Iterator { *; }
-keep class * implements io.nekohasekai.libbox.NeighborUpdateListener { *; }
-keep class * implements io.nekohasekai.libbox.Func { *; }

# Keep SingTun application, ViewModel reflection constructors, VPN service, platform bridge, iterators, and QS tile
-keep class com.singtun.android.SingTunApp { *; }
-keep class com.singtun.android.model.** { *; }
-keep class com.singtun.android.data.AppSettings { *; }
-keepclassmembers class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>();
}
-keep class com.singtun.android.ui.MainViewModel$* { *; }
-keep class com.singtun.android.vpn.LibboxPlatformBridge { *; }
-keep class com.singtun.android.vpn.LibboxPlatformBridge$** { *; }
-keep class com.singtun.android.vpn.ListStringIterator { *; }
-keep class com.singtun.android.vpn.ListNetworkInterfaceIterator { *; }
-keep class com.singtun.android.vpn.SingTunVpnService { *; }
-keep class com.singtun.android.vpn.SingTunVpnService$** { *; }
-keep class com.singtun.android.vpn.SingTunStateStore { *; }
-keep class com.singtun.android.tile.** { *; }

# Preserve attributes needed by JNI/gomobile/stack traces
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
