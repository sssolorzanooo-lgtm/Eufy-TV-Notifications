# R8 full mode (enabled by default in AGP 9+) strips no-arg constructors when a library
# rule only specifies `-keep class` without members. WorkManager creates WorkDatabase_Impl
# reflectively via Room.getGeneratedImplementation(), so without <init>() the app crashes
# immediately on startup inside InitializationProvider -> WorkManagerInitializer.
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep class androidx.work.impl.WorkDatabase_Impl {
    <init>();
}

# Keep WorkManager worker and Startup initializer constructors.
-keep class io.github.adamstottdev.updater.UpdateCheckWorker {
    <init>(...);
}
-keep class * implements androidx.startup.Initializer {
    <init>();
}

# Keep Fragment no-arg constructors for state restoration / configuration changes.
-keepclassmembers public class * extends androidx.fragment.app.Fragment {
    public <init>();
}

# Keep JNI entry points for 32-bit Node.js launcher.
-keepclasseswithmembernames class com.aistudio.eufytv.notifications.eufy.Node32 {
    native <methods>;
}
