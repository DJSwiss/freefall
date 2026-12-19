plugins {
    id("com.android.application")
    id("com.chaquo.python")
}

// The version of the Python brain this app embeds (pyproject.toml).
val brainVersion: String = Regex("""(?m)^version = "([^"]+)"""")
    .find(rootDir.resolve("../../pyproject.toml").readText())!!.groupValues[1]

android {
    namespace = "io.github.djswiss.freefall"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.djswiss.freefall"
        // AccessibilityService.takeScreenshot and ACTION_IME_ENTER need Android 11.
        minSdk = 30
        targetSdk = 36
        versionCode = 2
        versionName = brainVersion
        ndk {
            // Phones and tablets; x86_64 for the emulator.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // The release key lives outside the repository: FREEFALL_KEYSTORE names the
    // keystore file, FREEFALL_KEYSTORE_PASSWORD, FREEFALL_KEY_ALIAS and
    // FREEFALL_KEY_PASSWORD open it. Without them a release build is signed
    // with the debug key, so CI and forks still build.
    val keystore = System.getenv("FREEFALL_KEYSTORE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("FREEFALL_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FREEFALL_KEY_ALIAS") ?: "freefall"
                keyPassword = System.getenv("FREEFALL_KEY_PASSWORD")
                    ?: System.getenv("FREEFALL_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

chaquopy {
    defaultConfig {
        version = "3.13"
        // Chaquopy needs a build Python of the same minor version.
        System.getenv("FREEFALL_BUILD_PYTHON")?.let { buildPython(it) }
        pip {
            // What the brain imports while it serves the app (the rest of
            // pyproject.toml is the Mac/Windows capture, MCP and CLI).
            install("pillow==11.0.0")
            install("httpx==0.29.0")
            install("anyio==4.16.0")
            install("certifi==2026.11.20")
            install("h11==0.16.0")
            install("httpcore==1.0.9")
            install("idna==3.20")
            install("typing-extensions==4.16.0")
            install("websockets==15.0.1")
            install("python-socks==3.2.2")
        }
        // .py files only: the app starts faster and pyc mismatches never happen.
        pyc {
            src = false
        }
    }
    sourceSets {
        getByName("main") {
            // The brain itself, straight from the repository.
            srcDir("../../../src")
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
}
