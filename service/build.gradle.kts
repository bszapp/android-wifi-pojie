plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.bszapp.wifitoolbox.service"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 24

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        aidl = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

abstract class BuildNetworkEdge : Exec() {
    @get:OutputDirectory
    abstract val assets: DirectoryProperty
}

// Service-only executable. Keep it out of jniLibs and independent of rootfs.
val networkEdge = tasks.register<BuildNetworkEdge>("buildNetworkEdge") {
    val source = layout.projectDirectory.dir("src/main/cpp/android-edge")
    inputs.dir(source)
    inputs.dir(rootProject.layout.projectDirectory.dir("app/src/main/cpp/pcapparser/third_party/json"))
    assets.set(layout.buildDirectory.dir("generated/network-edge/assets"))
    val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val ndk = if (windows) "/var/cache/wlantool-android/android-ndk-r27c"
        else androidComponents.sdkComponents.sdkDirectory.get().dir("ndk/27.2.12479018").asFile.absolutePath
    inputs.property("ndk", ndk)
    workingDir(projectDir)
    val shell = if (windows) listOf("wsl.exe", "-d", "Ubuntu-24.04", "--exec", "bash")
        else listOf("bash")
    // Pass the script verbatim, including quotes and PATH entries containing spaces.
    commandLine(shell + listOf("-se", "--", ndk))
    standardInput = """
        CMAKE=cmake
        sdk_cmake="${'$'}1/../../cmake/3.22.1/bin/cmake"
        if [ -x "${'$'}sdk_cmake" ]; then
            CMAKE="${'$'}sdk_cmake"
            export PATH="${'$'}(dirname "${'$'}CMAKE"):${'$'}PATH"
        fi
        "${'$'}CMAKE" -S src/main/cpp/android-edge -B build/network-edge -G Ninja \
            -DCMAKE_TOOLCHAIN_FILE="${'$'}1/build/cmake/android.toolchain.cmake" \
            -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 \
            -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release
        "${'$'}CMAKE" --build build/network-edge --target android-edge
        "${'$'}CMAKE" --install build/network-edge --prefix "${'$'}PWD/build/generated/network-edge/assets"
    """.trimIndent().byteInputStream()
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(networkEdge, BuildNetworkEdge::assets)
}

// System API signatures are only needed by the compiler. Never package framework classes.
val compileNetworkApi = tasks.register<JavaCompile>("compileNetworkApi") {
    source("src/systemApi")
    classpath = files(androidComponents.sdkComponents.bootClasspath)
    destinationDirectory.set(layout.buildDirectory.dir("network-api/classes"))
    options.release.set(17)
}
val networkApi = tasks.register<Jar>("networkApi") {
    archiveFileName.set("network-api.jar")
    destinationDirectory.set(layout.buildDirectory.dir("network-api"))
    from(compileNetworkApi.flatMap { it.destinationDirectory })
}

dependencies {
    compileOnly(files(networkApi))
    implementation(project(":contract"))
    implementation(libs.kotlinx.coroutines.core)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.xz)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
