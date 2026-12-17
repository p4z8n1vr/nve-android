# JNI exports encode the class and native method names.
-keep class com.p4z8n1vr.nve.NativeArchive {
    native <methods>;
}

# pipeline_jni.cpp resolves this callback by name and descriptor.
-keepclassmembers class com.p4z8n1vr.nve.Patcher$Session {
    public int applyAsInt(int, int);
}

# NVE named resource access
# Keep generated resource types, their fields and initializers visible in DEX.
-keep class com.p4z8n1vr.nve.R { *; }
-keep class com.p4z8n1vr.nve.R$* { *; }

# Preserve generated bind()/inflate() bodies and named view fields.
-keep class com.p4z8n1vr.nve.databinding.ActivityMainBinding { *; }
-keep class com.p4z8n1vr.nve.databinding.ItemArchiveBinding { *; }

# Preserve resource reads in the activity. Other app code stays optimizable.
-keepclassmembers,allowshrinking,allowobfuscation class com.p4z8n1vr.nve.MainActivity {
    <methods>;
}
