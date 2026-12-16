plugins { id("com.android.application") }
android {
    ndkVersion = "30.0.16248370"
    namespace = "com.p4z8n1vr.nve"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        ndk { abiFilters += "arm64-v8a" }
        applicationId = "com.p4z8n1vr.nve"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-dev"
    }
    buildTypes {
        getByName("debug") {
            externalNativeBuild {
                cmake { arguments.add("-DNVE_STRIP_RELEASE=OFF") }
            }
        }
        getByName("release") {
            externalNativeBuild {
                cmake { arguments.add("-DNVE_STRIP_RELEASE=ON") }
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.packaging.jniLibs.keepDebugSymbols.add("**/libnve.so")
    }
}
