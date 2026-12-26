// MobiInfer 引擎（NPU 推理、模型下载、本地接口）。src/upstream 由 mobiinfer/sync.py 生成，自己写的只有 src/main
plugins { id("com.android.library") }

android {
    namespace = "com.mobiinfer.demo" // 引擎库按这个包名找 Kotlin 类，不能改
    compileSdk = 36
    defaultConfig { minSdk = 31 }
    sourceSets.getByName("main") {
        kotlin.directories.add("src/upstream/java")
        res.directories.add("src/upstream/res")
        assets.directories.add("src/upstream/assets")
        jniLibs.directories.add("src/upstream/jniLibs")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
