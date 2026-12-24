# Keep Kotlinx Serialization metadata and generated serializers intact under R8
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.mlbb.draftassistant.**$$serializer { *; }
-keepclassmembers class com.mlbb.draftassistant.core.** {
    *** Companion;
}
-keepclassmembers class com.mlbb.draftassistant.vision.** {
    *** Companion;
}
-keepclassmembers class com.mlbb.draftassistant.sync.** {
    *** Companion;
}
# Keep enum entries serialized by name/SerialName
-keepclassmembers enum com.mlbb.draftassistant.core.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep WorkManager CoroutineWorker constructor
-keep class com.mlbb.draftassistant.sync.BundleSyncWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep Android service & application entrypoints
-keep class com.mlbb.draftassistant.MlbbDraftApp { *; }
-keep class com.mlbb.draftassistant.MainActivity { *; }
-keep class com.mlbb.draftassistant.overlay.DraftWatchService { *; }

# Suppress harmless warnings from optional Kotlin/Coroutines annotations
-dontwarn java.lang.instrument.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
