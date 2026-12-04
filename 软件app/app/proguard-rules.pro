# Keep Gson generic type signatures & data models
-keepattributes Signature, InnerClasses, EnclosingMethod
-keep class com.aoying.monitor.model.** { *; }
-keep class com.aoying.monitor.network.BinancePriceWsClient$FundingRateInfo { *; }
-keep class com.aoying.monitor.license.LicenseManager$** { *; }

# Gson TypeToken
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
