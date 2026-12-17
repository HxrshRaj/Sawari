# JNI_OnLoad finds this class by name and registers its native methods, so R8 must keep the class name and the
# native method names/signatures in apps that use this library.
-keep class com.hxrsh.sawari.imgproc.NativeImageOps {
    native <methods>;
}
