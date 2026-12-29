plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.app.listbook.ext.welib"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // compileOnly: provided by the host app at runtime
    compileOnly(project(":source-api"))
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}

// Produce a DEX jar (welib.jar) that Listbook can download and load.
tasks.register("makeExtension") {
    dependsOn("assembleRelease")
    doLast {
        val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
            ?: "C:/Users/cjn64/AppData/Local/Android/Sdk"
        val btDir = File(sdk, "build-tools").listFiles()?.sortedBy { it.name }?.lastOrNull()
            ?: error("No build-tools found in $sdk")
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val d8 = File(btDir, if (isWin) "d8.bat" else "d8").absolutePath
        val classesJar = layout.buildDirectory.file("intermediates/aar_main_jar/release/syncReleaseLibJars/classes.jar").get().asFile
        if (!classesJar.exists()) error("classes.jar not found at $classesJar - build failed?")
        val outDir = layout.buildDirectory.dir("extension").get().asFile
        outDir.mkdirs()
        val outJar = File(outDir, "welib.jar")
        val proc = ProcessBuilder(d8, "--release", "--output", outJar.absolutePath, classesJar.absolutePath)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) error("d8 failed ($code): $out")
        println("Extension jar: ${outJar.absolutePath} (${outJar.length()} bytes)")
    }
}
