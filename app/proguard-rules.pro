# Имена классов в стектрейсах читаемые — APK почти не растёт.
-dontobfuscate

## NewPipeExtractor (из официальных правил NewPipe)
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
# Rhino (JS-интерпретатор для расшифровки ссылок) хранится целиком: часть классов он
# грузит по имени. Кроме двух пакетов, которые на Android не работают в принципе:
#  optimizer — компилятор JS в байткод JVM (NewPipe включает режим интерпретатора, а без
#              Codegen Rhino сам переходит на интерпретатор);
#  engine    — привязка к javax.script, которого на Android нет.
-keep class !org.mozilla.javascript.optimizer.**,!org.mozilla.javascript.engine.**,org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**
-dontwarn java.beans.**
-dontwarn com.google.re2j.**

-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    !static !transient <fields>;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
}

-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
