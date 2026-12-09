# Keep Chaquopy bridge & JS interface methods intact
-keepattributes *Annotation*
-keepclassmembers class com.vcp.trading.bridge.VcpBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
