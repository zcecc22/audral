# Audral reaches nothing by name, so its own code needs no keep rules: what the manifest names is
# kept by the Android Gradle plugin.

# R8 9.5.29 picks one of two types for a parameter of this method, differently from run to run, and the
# release could then not be reproduced (found in Caret). Left alone by the optimiser, it is stable.
-keepclassmembers,allowshrinking,allowobfuscation class kotlinx.coroutines.flow.FlowKt__LimitKt {
    *** *emitAbort*(...);
}
