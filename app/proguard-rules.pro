
# sherpa-onnx is native code that reads its settings from these classes field by field, by name, and makes its results
# from others. R8 can't see that, and the speech library then fails with the first sample. Only the release build shows it.
-keep class com.k2fsa.sherpa.onnx.** { *; }
