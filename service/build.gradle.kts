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
