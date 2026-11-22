plugins {
    alias(libs.plugins.android.library)
}

abstract class StageCardManagerScript : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val script: RegularFileProperty
    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @TaskAction
    fun stage() {
        val source = script.get().asFile
        val directory = destination.get().asFile
        directory.mkdirs()
        source.copyTo(directory.resolve(source.name), overwrite = true)
    }
}

androidComponents.onVariants { variant ->
    val stage = tasks.register<StageCardManagerScript>("stage${variant.name.replaceFirstChar { it.uppercase() }}CardManagerScript") {
        script.set(rootProject.layout.projectDirectory.file("rftoolbuilder/src/wlantool/world_card_manager.py"))
    }
    requireNotNull(variant.sources.resources).addGeneratedSourceDirectory(stage, StageCardManagerScript::destination)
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

dependencies {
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
