# ApexPad R8 optimization rules — keep only what is required for Camera2 + ZXing QRCodeReader

-dontwarn com.google.zxing.**
-keep class com.apexpad.client.MainActivity { *; }

# Strip verbose debug logging calls in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
