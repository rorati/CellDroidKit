plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

group = "dev.celldroid.kit"
version = "1.0.0"

android {
    namespace = "dev.celldroid.kit.crypto"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 26
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                cFlags("-O3", "-std=c11", "-Wall", "-Wextra")
                arguments("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    api(project(":core-pkg"))
    testImplementation(libs.junit)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "native-crypto"
            afterEvaluate {
                from(components["release"])
            }
        }
    }
}

// ---- Biblioteca nativa do host (Linux) para os testes JVM exercitarem o JNI de verdade.
// Compilada com o compilador C do sistema; sem compilador ou fora do Linux os testes nativos
// continuam sendo ignorados por assumeTrue (comportamento anterior).
val hostJniDir = layout.buildDirectory.dir("host-jni")
val nativeSources = fileTree("src/main/cpp") { include("*.c", "*.h"); exclude("test_*.c") }
val hostCompiler = listOf("/usr/bin/cc", "/usr/bin/gcc", "/usr/bin/clang").firstOrNull { File(it).canExecute() }
val isLinuxHost = System.getProperty("os.name").lowercase().startsWith("linux")

val hostArch = System.getProperty("os.arch").lowercase()
val isX86_64Host = hostArch == "amd64" || hostArch == "x86_64"
val isArm64Host = hostArch == "aarch64" || hostArch == "arm64"

val buildHostJni by tasks.registering {
    description = "Compila libcelldroidcrypto.so para o host Linux (testes JNI com -Xcheck:jni)."
    val javaHome = File(System.getProperty("java.home"))
    val outDir = hostJniDir.get().asFile
    val output = File(outDir, "libcelldroidcrypto.so")
    inputs.files(nativeSources)
    outputs.file(output)
    onlyIf { isLinuxHost && hostCompiler != null && File(javaHome, "include/jni.h").isFile }
    doLast {
        outDir.mkdirs()
        val cc = hostCompiler ?: "cc"
        val baseFlags = listOf(
            cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC",
            "-fvisibility=hidden", "-ffunction-sections", "-fdata-sections",
            "-I${javaHome}/include", "-I${javaHome}/include/linux",
        )
        fun runCc(args: List<String>) {
            val proc = ProcessBuilder(args).redirectErrorStream(true).start()
            val log = proc.inputStream.bufferedReader().readText()
            if (proc.waitFor() != 0) {
                throw GradleException("Falha ao compilar biblioteca JNI do host:\n$log")
            }
        }
        val allC = nativeSources.files.filter { it.extension == "c" }.sortedBy { it.name }
        val objects = ArrayList<String>()
        for (src in allC) {
            val obj = File(outDir, "${src.nameWithoutExtension}.o")
            val extra = when {
                src.name == "pkg_crypto_x86.c" && isX86_64Host -> listOf("-maes", "-msse4.1")
                src.name == "pkg_crypto_arm64.c" && isArm64Host -> listOf("-march=armv8-a+crypto")
                else -> emptyList()
            }
            runCc(baseFlags + extra + listOf("-c", src.absolutePath, "-o", obj.absolutePath))
            objects += obj.absolutePath
        }
        runCc(listOf(cc, "-shared", "-pthread", "-Wl,--gc-sections") + objects + listOf("-o", output.absolutePath))
    }
}

tasks.withType<Test>().configureEach {
    if (isLinuxHost && hostCompiler != null) {
        dependsOn(buildHostJni)
        systemProperty("java.library.path", hostJniDir.get().asFile.absolutePath)
        jvmArgs("-Xcheck:jni")
    }
}
