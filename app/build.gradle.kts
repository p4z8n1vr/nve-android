plugins { id("com.android.application") }

val nveVersionName = "0.1.0"
val nveAbi = "arm64-v8a"

// Choose the full history count at configuration time. CI source archives
// and shallow clones may supply the full count via -PnveVersionCode.
val nveVersionCode = providers.gradleProperty("nveVersionCode").orNull?.trim()?.toInt()
    ?: run {
        val repo = rootProject.projectDir
        check(repo.resolve(".git").exists()) {
            "Missing Git history. Supply the full commit count with -PnveVersionCode=<count>."
        }
        fun gitOutput(vararg arguments: String): String = providers.exec {
            workingDir(repo)
            commandLine("git", *arguments)
        }.standardOutput.asText.get().trim()

        check(gitOutput("rev-parse", "--is-shallow-repository") == "false") {
            "Shallow clone. Fetch full history or supply -PnveVersionCode=<count>."
        }
        gitOutput("rev-list", "--count", "HEAD").toInt()
    }

require(nveVersionCode in 1..2_100_000_000) { "Invalid Android version code: $nveVersionCode" }

android {
    ndkVersion = "30.0.16248370"
    namespace = "com.p4z8n1vr.nve"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"
    buildFeatures { viewBinding = true }
    defaultConfig {
        ndk { abiFilters += nveAbi }
        applicationId = "com.p4z8n1vr.nve"
        minSdk = 30
        targetSdk = 37
        versionCode = nveVersionCode
        versionName = nveVersionName
    }
    val nveKeystore = System.getenv("NVE_KEYSTORE")?.takeIf { it.isNotBlank() }
    val nveSigning = if (nveKeystore != null) {
        signingConfigs.create("release") {
            storeFile = project.file(nveKeystore)
            storePassword = System.getenv("NVE_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("NVE_KEY_ALIAS")
            keyPassword = System.getenv("NVE_KEY_PASSWORD")
        }
    } else {
        signingConfigs.getByName("debug")
    }

    signingConfigs.configureEach {
        enableV1Signing = true
        enableV2Signing = true
        enableV3Signing = true
    }

    buildTypes {
        getByName("debug") {
            externalNativeBuild {
                cmake { arguments.add("-DNVE_STRIP_RELEASE=OFF") }
            }
        }
        getByName("release") {
            signingConfig = nveSigning
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    onVariants(selector().all()) { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName.set("NVE-Patcher_v${nveVersionName}_${nveAbi}_${variant.name}.apk")
        }
    }

    onVariants(selector().withBuildType("debug")) { variant ->
        variant.packaging.jniLibs.keepDebugSymbols.add("**/libnve.so")
    }
}

dependencies {
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
}
