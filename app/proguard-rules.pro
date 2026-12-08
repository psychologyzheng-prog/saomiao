-keep class org.opencv.** { *; }
-keepclassmembers class org.opencv.** { *; }
-dontwarn org.opencv.**
-dontwarn java.awt.**

-keep class com.officescan.app.viewmodel.ScanViewModel {
    <init>(android.app.Application);
}
