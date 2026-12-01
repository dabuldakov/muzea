# R8: release-сборка обфусцируется и сжимается.
# Ниже — keep-правила для рефлексии (Gson/Retrofit), Hilt и бинарной сериализации.

# Аннотации и generic-сигнатуры нужны Retrofit/Gson для рефлексии.
-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations

# DTO и доменные модели читаются Gson по @SerializedName.
-keep class com.example.muzea.data.model.** { *; }
-keep class com.example.muzea.domain.model.** { *; }
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Retrofit-сервисы и generic-ответы.
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-keepclasseswithmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}

# Hilt/Dagger: сгенерированный код ссылается на эти типы.
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }

# Glide module и его внутренние enum/парсеры.
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule { <init>(...); }
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** { *; }

# Аргументы фрагментов передаются через Bundle как Serializable.
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    !static !transient <fields>;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# Retrofit-сервисы: R8 не должен выкидывать методы и generic-сигнатуры,
# иначе Gson парсит Response<List<T>> как сырой Object и падает cast.
-keep,allowobfuscation interface com.example.muzea.data.api.** { *; }
-keep class com.example.muzea.data.api.GitHubRelease { *; }
-keep class com.example.muzea.data.api.GitHubAsset { *; }

# AppUpdate и ChangelogGroup: R8 специализировал List под ArrayList и
# вставлял checkcast. Пустой changelog приходил как EmptyList и ронял
# приложение на старте (ClassCastException в AppUpdateRepository).
-keep,allowobfuscation class com.example.muzea.data.repository.AppUpdate { *; }
-keep,allowobfuscation class com.example.muzea.data.repository.ChangelogGroup { *; }

# Gson TypeToken и его наследники.
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# Очередь исходящих: Gson читает OutboxItem рефлексией. Без keep R8
# стирал generic-тип attachments, и после перезапуска падало
# ClassCastException LinkedTreeMap -> MessageAttachment.
-keep class com.example.muzea.data.repository.OutboxItem { *; }
-keep class com.example.muzea.data.repository.OutboxStore { *; }
