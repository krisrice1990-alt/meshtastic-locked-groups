# Mesh Messenger release shrinking/obfuscation (R8).
# Manifest-declared components must keep their names.
-keep class com.meshmessenger.app.App { *; }
-keep class com.meshmessenger.app.MainActivity { *; }
-keep class com.meshmessenger.app.CrashActivity { *; }
-keep class com.meshmessenger.app.MeshService { *; }
-keep class com.meshmessenger.app.BootReceiver { *; }
# No reflection/serialization of app classes; everything else may
# be shrunk and renamed. Strip any stray debug logging calls.
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** v(...);
}
