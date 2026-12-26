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

# ONNX Runtime ships no rules. Its native code looks these classes and their members up by name.
-keep class ai.onnxruntime.MapInfo,
    ai.onnxruntime.NodeInfo,
    ai.onnxruntime.OnnxMap,
    ai.onnxruntime.OnnxModelMetadata,
    ai.onnxruntime.OnnxSequence,
    ai.onnxruntime.OnnxSparseTensor,
    ai.onnxruntime.OnnxTensor,
    ai.onnxruntime.OnnxValue,
    ai.onnxruntime.OrtException,
    ai.onnxruntime.SequenceInfo,
    ai.onnxruntime.TensorInfo,
    ai.onnxruntime.ValueInfo { *; }
