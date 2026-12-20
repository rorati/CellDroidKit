# Pontes JNI
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class dev.celldroid.kit.crypto.NativeCryptoBridge {
    *;
}
-keep class dev.celldroid.kit.crypto.AndroidUserKeyVault { *; }
-keep class dev.celldroid.core.crypto.** { *; }
-keep class dev.celldroid.core.self.** { *; }
-keep class dev.celldroid.core.license.** { *; }

# kotlinx.serialization (RepackManifest, PkgTaskRecord, telemetria, BenchmarkReport/Status)
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keep,includedescriptorclasses class dev.celldroid.**$$serializer { *; }
-keepclassmembers class dev.celldroid.** {
    *** Companion;
}
-keepclasseswithmembers class dev.celldroid.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers enum dev.celldroid.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ---- Módulos .cdk (:module-api / :core-runtime) ----
# Módulos são DEX compilados à parte e ligados por nome contra classes do host em tempo de
# execução: nada do contrato pode ser renomeado, removido ou ter assinaturas alteradas.
-keep class dev.celldroid.api.** { *; }
-keep interface dev.celldroid.api.** { *; }
-keep class dev.celldroid.runtime.** { *; }
-keep interface dev.celldroid.runtime.** { *; }
-keep class dev.celldroid.kit.module.FilteringApiClassLoader { *; }

# Metadados Kotlin e tipos funcionais usados nas assinaturas do contrato.
-keep class kotlin.Metadata { *; }
-keep class kotlin.jvm.functions.** { *; }
-keep class kotlinx.coroutines.flow.StateFlow* { *; }
-keep class kotlinx.coroutines.flow.MutableStateFlow* { *; }

# O empacotador de módulos não embute stdlib/coroutines/serialization: o módulo usa as cópias do
# host (liberadas por FilteringApiClassLoader). Mantê-las íntegras evita NoSuchMethodError.
-keep class kotlin.** { *; }
-keep interface kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep interface kotlinx.coroutines.** { *; }
-keep class kotlinx.serialization.** { *; }
-keep interface kotlinx.serialization.** { *; }
-dontwarn kotlinx.coroutines.debug.**
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod, RuntimeVisibleAnnotations, AnnotationDefault, SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# Public reader types referenced by the signed downloads module.
-keep class dev.celldroid.core.updates.TitleUpdateChecker { public *; }
-keep class dev.celldroid.core.updates.TitleUpdateLookupResult { public *; }
-keep class dev.celldroid.core.updates.TitleUpdateLookupResult$Available { public *; }
-keep class dev.celldroid.core.updates.TitleUpdateLookupResult$UpToDateOrNotFound { public *; }
-keep class dev.celldroid.core.updates.TitleUpdateLookupResult$Failure { public *; }
-keep class dev.celldroid.core.updates.TitleUpdateManifest { public *; }
-keep class dev.celldroid.core.updates.TitleUpdatePackage { public *; }
-keep class dev.celldroid.core.updates.UpdateVerifyResult { public *; }
-keep class dev.celldroid.core.sfo.SfoParser { public *; }
-keep class dev.celldroid.core.sfo.SfoDocument { public *; }
-keep class dev.celldroid.core.sfo.SfoEntry { public *; }
-keep class dev.celldroid.core.sfo.SfoFormat { public *; }
-keep class dev.celldroid.core.sfo.SfoFormatException { public *; }
