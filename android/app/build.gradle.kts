plugins { id("com.android.application") }

android {
    namespace = "local.chat.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "local.chat.app"
        minSdk = 31
        targetSdk = 36
        versionCode = 22
        versionName = "0.15.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // 自己装自己用：用本机的调试签名，不上架
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false // 2026-12-12 用户要求关掉；要读日志、调网页时临时改成 true，改完再关
        }
    }
    // NPU 的库要解成真实文件，DSP 才读得到；htp 库是 DSP 用的格式，不能剥符号
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols.add("**/libggml-htp-*.so") } }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies { implementation(project(":engine")) }
