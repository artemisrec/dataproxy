# Add project specific ProGuard rules here.
# Keep app entry points
-keep class com.dataproxy.MainActivity { *; }
-keep class com.dataproxy.service.ProxyService { *; }
-keep class com.dataproxy.DataProxyApplication { *; }

# Android instantiates the assistant services by the names in the manifest and
# res/xml/assistant.xml.
-keep class com.dataproxy.assistant.AssistantService { <init>(); }
-keep class com.dataproxy.assistant.AssistantSessionService { <init>(); }
-keep class com.dataproxy.assistant.AssistantRecognitionService { <init>(); }

# ShizukuShell reaches Shizuku.newProcess (private) by reflection
-keep class rikka.shizuku.Shizuku { *; }

# Keep coroutines internals
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
