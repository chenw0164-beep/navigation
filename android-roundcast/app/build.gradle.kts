import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.roundmap.link175"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.roundmap.link175"
        minSdk = 24
        targetSdk = 37
        versionCode = 21
        versionName = "1.3.14"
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
        // Windows aidl.exe emits GBK paths in .d files for non-ASCII/space paths; generate cleanly below.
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
        val compiler = listOf("36.1.0", "36.0.0", "35.0.0", "37.0.0")
            .map { sdk.resolve("build-tools/$it/aidl.exe") }
            .firstOrNull { it.isFile }
            ?: throw GradleException("aidl.exe not found in ${sdk.resolve("build-tools")}")
        val framework = listOf("android-37.0", "android-36.1", "android-36", "android-35")
            .map { sdk.resolve("platforms/$it/framework.aidl") }
            .firstOrNull { it.isFile }
            ?: throw GradleException("framework.aidl not found in ${sdk.resolve("platforms")}")
        val output = localAidlOutput.get().asFile
        if (output.exists()) output.deleteRecursively()
        output.mkdirs()
        sources.files.sortedBy { it.path }.forEach { source ->
            val command = listOf(
                compiler.path,
                "-p${framework.path}",
                "-I${file("src/main/aidl").path}",
                "-o${output.path}",
                source.path
            )
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val diagnostic = process.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) throw GradleException("AIDL generation failed: $diagnostic")
        }
        output.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { generated ->
            val raw = generated.readBytes().toString(Charsets.ISO_8859_1)
            generated.writeBytes(
                raw.lineSequence().filterNot { it.startsWith(" * Using:") }
                    .joinToString("\n").toByteArray(Charsets.ISO_8859_1)
            )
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
    testImplementation("org.json:json:20240303")
    debugImplementation(libs.androidx.compose.ui.tooling)
}
