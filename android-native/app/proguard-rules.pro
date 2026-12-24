# Release shrinking rules, on top of proguard-android-optimize.txt and the rules the libraries
# ship. tools/check_release_shrink.py verifies the result of a release build.

# Crash reports are sent to our own server and read there as they are. Gson also takes JSON
# field names from the Java field names.
-dontobfuscate
# Optimizing would renumber lines and replace source file names, so that a trace could only be
# read with the mapping.txt of that exact build.
-dontoptimize
-keepattributes SourceFile,LineNumberTable

# Gson fills and reads these by reflection: fields that no code touches and constructors that no
# code calls must survive. A new class in DTOs.kt must be added here (ReleaseShrinkRulesTest).
-keep class com.darius.listmanager.network.ActiveSessionInfo,
    com.darius.listmanager.network.AddItemRequest,
    com.darius.listmanager.network.CompleteSessionResponse,
    com.darius.listmanager.network.CrashReportRequest,
    com.darius.listmanager.network.CreateSessionRequest,
    com.darius.listmanager.network.DistributorCreate,
    com.darius.listmanager.network.DistributorDTO,
    com.darius.listmanager.network.GlobalSessionDTO,
    com.darius.listmanager.network.GlobalSessionItemDTO,
    com.darius.listmanager.network.InventoryClearRequest,
    com.darius.listmanager.network.InventoryDTO,
    com.darius.listmanager.network.InventoryItemCreate,
    com.darius.listmanager.network.InventoryItemDTO,
    com.darius.listmanager.network.InventoryItemUpdate,
    com.darius.listmanager.network.InviteCreateRequest,
    com.darius.listmanager.network.InviteDTO,
    com.darius.listmanager.network.LoginRequest,
    com.darius.listmanager.network.LoginResponse,
    com.darius.listmanager.network.PresenceUserDTO,
    com.darius.listmanager.network.ProductCreate,
    com.darius.listmanager.network.ProductDTO,
    com.darius.listmanager.network.RefreshTokenRequest,
    com.darius.listmanager.network.RegisterRequest,
    com.darius.listmanager.network.RegisterResponse,
    com.darius.listmanager.network.StatsDTO,
    com.darius.listmanager.network.TeamCreateRequest,
    com.darius.listmanager.network.TeamDTO,
    com.darius.listmanager.network.TeamMemberDTO,
    com.darius.listmanager.network.UpdateItemRequest,
    com.darius.listmanager.network.UpdateUserRequest,
    com.darius.listmanager.network.UserDTO {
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
