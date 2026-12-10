import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.myapplication"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.myapplication"
        minSdk = 24
        targetSdk = 37
        versionCode = 6
        versionName = "1.2.3-diagnostic"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        // Windows aidl.exe emits GBK dependency paths for Chinese directories,
        // while AGP reads that .d file as UTF-8. Generate the same Java sources
        // without a dependency file; Gradle tracks the AIDL inputs below.
        aidl = false
    }
}

val localAidlOutput = layout.buildDirectory.dir("generated/localAidl")
val generateLocalAidl by tasks.registering {
    val sources = fileTree("src/main/aidl") { include("**/*.aidl") }
    inputs.files(sources)
    outputs.dir(localAidlOutput)
    doLast {
        val properties = Properties()
        rootProject.file("local.properties").inputStream().use { properties.load(it) }
        val sdk = file(properties.getProperty("sdk.dir"))
        val compiler = sdk.resolve("build-tools/36.0.0/aidl.exe")
        val framework = sdk.resolve("platforms/android-37.0/framework.aidl")
        val output = localAidlOutput.get().asFile
        output.mkdirs()
        sources.files.sortedBy { it.path }.forEach { source ->
            val command = listOf(compiler.path, "-p${framework.path}", "-o${output.path}",
                "-I${file("src/main/aidl").path}", source.path)
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val diagnostic = process.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) throw GradleException("AIDL generation failed: $diagnostic")
        }
        // Only the generated command-line comment uses the Windows code page.
        // Remove that non-semantic line byte-for-byte, preserving interface code.
        output.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { generated ->
            val raw = generated.readBytes().toString(Charsets.ISO_8859_1)
            generated.writeBytes(raw.lineSequence().filterNot { it.startsWith(" * Using:") }
                .joinToString("\n").toByteArray(Charsets.ISO_8859_1))
        }
    }
}
android.sourceSets.getByName("main").java.directories.add(localAidlOutput.get().asFile.path)
tasks.named("preBuild").configure { dependsOn(generateLocalAidl) }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
