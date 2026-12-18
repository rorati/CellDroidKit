-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
# JNI_OnLoad registra os métodos nativos via RegisterNatives procurando a classe, os nomes e as
# assinaturas exatas (JNI_BRIDGE_CLASS em jni_bridge.c): nada desta ponte pode ser renomeado ou
# removido pelo R8, inclusive métodos `external` ainda não usados pelo app.
-keep class dev.celldroid.kit.crypto.NativeCryptoBridge {
    *;
}
