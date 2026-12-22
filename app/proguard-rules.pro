# UserSend ProGuard rules

-keepattributes Signature, InnerClasses, EnclosingMethod

# zxing core (QR code generation only)
-dontwarn com.google.zxing.**

# nanohttpd (embedded web server)
-dontwarn org.nanohttpd.**
