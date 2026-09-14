# JNI looks these up by name, so R8 must not rename or remove them.
-keep class dev.pocketagent.llama.LlamaEngine {
    native <methods>;
}
-keep interface dev.pocketagent.llama.LlamaEngine$Listener { *; }
-keepclassmembers class * implements dev.pocketagent.llama.LlamaEngine$Listener {
    void onDelta(java.lang.String, java.lang.String);
}
