# Names used by JNI_OnLoad.
-keep class app.solstone.core.rust.PhoneRust {
    *;
}

# RegisterNatives descriptors and method lookups from the native session.
-keep interface app.solstone.core.rust.KeyedSave { *; }
-keep interface app.solstone.core.rust.KeyedGuard { *; }
-keepclassmembers class * implements app.solstone.core.rust.KeyedSave {
    boolean save(byte[]);
}
-keepclassmembers class * implements app.solstone.core.rust.KeyedGuard {
    boolean guard(int);
    int proof(byte[]);
}
