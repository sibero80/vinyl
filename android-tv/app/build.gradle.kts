import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vinylviz"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vinylviz"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "4.6.0"
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments("-DANDROID_STL=c++_shared")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

val hostDspOsName = System.getProperty("os.name").lowercase()
val hostDspIsWin = hostDspOsName.contains("win")
val hostDspIsMac = hostDspOsName.contains("mac")
val hostDspExt = when {
    hostDspIsWin -> "dll"
    hostDspIsMac -> "dylib"
    else -> "so"
}
val hostDspOsInclude = when {
    hostDspIsWin -> "win32"
    hostDspIsMac -> "darwin"
    else -> "linux"
}
val hostDspDir = layout.buildDirectory.dir("host_dsp")
val hostDspLib = hostDspDir.map { it.file("libvinylviz_dsp.$hostDspExt") }

fun findHostCppCompiler(): String {
    val pathDirs = (System.getenv("PATH") ?: "").split(File.pathSeparator)
    val exts = if (hostDspIsWin) listOf(".exe", "") else listOf("")
    for (name in listOf("g++", "clang++")) {
        for (dir in pathDirs) {
            if (dir.isBlank()) continue
            for (ext in exts) {
                val cand = File(dir, "$name$ext")
                if (cand.isFile && cand.canExecute()) return cand.absolutePath
            }
        }
    }
    return "g++"
}

val buildHostDspLib by tasks.registering(Exec::class) {
    val srcCore = file("src/main/cpp/dsp_core.cpp")
    val srcHdr = file("src/main/cpp/dsp_core.hpp")
    val srcJni = file("src/main/cpp/dsp_jni.cpp")
    inputs.files(srcCore, srcHdr, srcJni)
    outputs.file(hostDspLib)
    doFirst {
        hostDspDir.get().asFile.mkdirs()
    }
    val javaHome = System.getProperty("java.home")
    val cxx = findHostCppCompiler()
    val flags = mutableListOf(
        cxx, "-std=c++17", "-shared", "-O3",
        "-fno-math-errno", "-fno-trapping-math", "-Wall", "-Wextra",
    )
    if (!hostDspIsWin) flags.add("-fPIC")
    flags.addAll(
        listOf(
            "-I$javaHome/include",
            "-I$javaHome/include/$hostDspOsInclude",
            "-I${file("src/main/cpp").absolutePath}",
            srcCore.absolutePath,
            srcJni.absolutePath,
            "-o",
            hostDspLib.get().asFile.absolutePath,
        )
    )
    commandLine(flags)
}

tasks.withType<Test>().configureEach {
    dependsOn(buildHostDspLib)
    systemProperty("vinylviz.dsp.hostlib", hostDspLib.get().asFile.absolutePath)
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("org.java-websocket:Java-WebSocket:1.5.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
