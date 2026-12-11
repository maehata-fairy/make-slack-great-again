# Android backend (the Java side is in packaging/android).
target_sources(plat PRIVATE
    src/android/android_app.cpp
    src/android/android_jni.cpp
    src/android/android_keys.cpp
    src/android/android_touch.cpp)
target_compile_definitions(plat PUBLIC PLAT_HAS_ANDROID)
find_package(Threads REQUIRED)
target_link_libraries(plat PUBLIC android log Threads::Threads)
