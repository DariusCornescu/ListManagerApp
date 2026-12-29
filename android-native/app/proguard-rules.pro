# Release shrinking rules, on top of proguard-android-optimize.txt and the rules the libraries
# ship. tools/check_release_shrink.py verifies the result of a release build.

# Crash reports are sent to our own server and read there as they are. Gson also takes JSON
# field names from the Java field names.
-dontobfuscate
# Optimizing would renumber lines and replace source file names, so that a trace could only be
# read with the mapping.txt of that exact build.
-dontoptimize
-keepattributes SourceFile,LineNumberTable

# Gson fills and reads the DTOs by reflection: fields that no code touches and constructors that
# no code calls must survive. The whole package, so that a new DTO needs no rule of its own.
-keep class com.darius.listmanager.network.** {
    <fields>;
    <init>(...);
}

# Retrofit 2.9.0 predates R8 full mode, which drops the generic signature of any class that is
# not kept. Retrofit reads Response<T>, Call<T> and the Continuation<T> of suspend functions.
-keep,allowshrinking,allowoptimization class retrofit2.Response
-keep,allowshrinking,allowoptimization interface retrofit2.Call
-keep,allowshrinking,allowoptimization class kotlin.coroutines.Continuation

# Sign in with Google: Credential Manager loads its Play services provider by name, from the
# manifest. This is the rule Google's setup guide asks for.
-if class androidx.credentials.CredentialManager
-keep class androidx.credentials.playservices.** { *; }
