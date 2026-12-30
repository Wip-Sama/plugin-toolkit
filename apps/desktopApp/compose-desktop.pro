# General stability for Multiplatform/Compose
-keepattributes Signature, Exceptions, *Annotation*, InnerClasses, EnclosingMethod
-keepattributes SourceFile, LineNumberTable

# Preserve ServiceLoader directory structure
-keepdirectories META-INF/services

# Kotlin Serialization
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keepclassmembers class **$serializer {
    public static final **$serializer INSTANCE;
}
-keepclassmembers class * {
    *** Companion;
}
-keepclassmembers class * {
    *** serializer(...);
}
# Keep all @Serializable classes and their members
-keep @kotlinx.serialization.Serializable class * { *; }

# Ktor engines and ServiceLoader
-keepnames class io.ktor.**
-keepnames interface io.ktor.**
-keep class io.ktor.serialization.kotlinx.** { *; }
-keep class io.ktor.client.engine.cio.** { *; }
-keep class io.ktor.client.HttpClientEngineContainer { *; }
-keep class io.ktor.serialization.kotlinx.KotlinxSerializationExtensionProvider { *; }
-keep class io.ktor.serialization.kotlinx.json.KotlinxSerializationJsonExtensionProvider { *; }
-dontwarn io.ktor.**

# JNA
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-dontwarn com.sun.jna.**

# DBus-Java
-keep class org.freedesktop.dbus.** { *; }
-keep interface org.freedesktop.dbus.** { *; }
-keep class cx.ath.matthew.** { *; }
-dontwarn org.freedesktop.dbus.**
-dontwarn cx.ath.matthew.**

# Koin - DI framework (keep reflection-accessed core & Compose runtime hooks)
-keep class org.koin.core.Koin { *; }
-keep class org.koin.core.KoinApplication { *; }
-keep class org.koin.core.definition.** { *; }
-keep class org.koin.core.module.** { *; }
-keep class org.koin.core.scope.** { *; }
-keep class org.koin.compose.** { *; }
-keepnames class org.koin.**
-dontwarn org.koin.**

# JNI native methods (e.g. NativeDrag + TitleBarRect descriptor)
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class org.wip.plugintoolkit.ui.titlebar.NativeDrag** { *; }

# Compose generated resources & targeted reflection boundaries
-keep class plugintoolkit.composeapp.generated.resources.** { *; }
-keep class org.wip.plugintoolkit.AppConfig { *; }
-keep class org.wip.plugintoolkit.features.navigation.model.Screen** { *; }
-keep class org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy { *; }
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}

# Control plane & core/lock/logging runtime ABI reused by the deduplicated bundled CLI (cli/bin/ptk)
-keep class org.wip.plugintoolkit.control.** { *; }
-keep interface org.wip.plugintoolkit.control.** { *; }
-keep class org.wip.plugintoolkit.core.SystemConfig** { *; }
-keep interface org.wip.plugintoolkit.core.SystemConfig** { *; }
-keep class org.wip.plugintoolkit.core.PortableSystemConfig** { *; }
-keep class org.wip.plugintoolkit.core.DefaultSystemConfig** { *; }
-keep class org.wip.plugintoolkit.core.CoroutineModuleKt { *; }
-keep class org.wip.plugintoolkit.core.LogicModule_jvmKt { *; }
-keep class org.wip.plugintoolkit.core.StandaloneKoinKt { *; }
-keep class org.wip.plugintoolkit.core.logging.** { *; }
-keep class org.wip.plugintoolkit.core.utils.AppLockManager** { *; }
-keep class org.wip.plugintoolkit.core.utils.LockResult** { *; }
-keep interface org.wip.plugintoolkit.core.utils.LockResult** { *; }
-keep class org.wip.plugintoolkit.core.utils.LockOwnerType { *; }
-keep class org.wip.plugintoolkit.core.utils.LockInfo** { *; }
-keep class org.wip.plugintoolkit.core.utils.PlatformPathUtils** { *; }
-keep class org.wip.plugintoolkit.core.utils.PlatformUtils** { *; }
-keep class org.wip.plugintoolkit.core.utils.FileUtils** { *; }
-keep class org.wip.plugintoolkit.core.utils.FormatUtils { *; }
-keep class org.wip.plugintoolkit.core.utils.RealFileSystem** { *; }

# Plugin API and Entry Points (public SDK ABI loaded by dynamic plugin JARs)
-keep class org.wip.plugintoolkit.api.** { *; }
-keep interface org.wip.plugintoolkit.api.** { *; }
-keepnames class * implements org.wip.plugintoolkit.api.PluginEntry
-keep class * implements org.wip.plugintoolkit.api.PluginEntry { *; }
-keep class * implements org.wip.plugintoolkit.api.DataProcessor { *; }
-keep class * implements org.wip.plugintoolkit.api.PluginContext { *; }
-keepclassmembers class * implements org.wip.plugintoolkit.api.PluginEntry {
    public <init>();
}
# Keep all public methods in DataProcessor implementations as they may be called via reflection
-keepclassmembers class * implements org.wip.plugintoolkit.api.DataProcessor {
    public <methods>;
}

# Keep main class
-keepclassmembers class org.wip.plugintoolkit.MainKt {
    public static void main(java.lang.String[]);
}

# AndroidX Lifecycle and Navigation3
-keep class androidx.lifecycle.** { *; }
-keep interface androidx.lifecycle.** { *; }
-keep class androidx.navigation3.** { *; }
-keep interface androidx.navigation3.** { *; }
-dontwarn androidx.**

# FileKit and Skia
-dontwarn io.github.vinceglb.filekit.**
-dontwarn org.jetbrains.skia.**
-dontwarn org.jetbrains.skiko.**
-dontwarn com.jetbrains.**
