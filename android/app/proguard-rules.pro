# Keep Chaquopy bridge & JS interface methods intact
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class com.vcp.trading.bridge.VcpBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# Keep Room, WorkManager, and App Startup reflection constructors (R8 full mode)
-keep class * extends androidx.room.RoomDatabase {
    public <init>();
    <methods>;
}
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.startup.Initializer {
    public <init>();
}
-keep class com.vcp.trading.worker.** { *; }
-keep class com.vcp.trading.receiver.** { *; }
-keep class com.vcp.trading.service.** { *; }
