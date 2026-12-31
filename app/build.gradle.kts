plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktfmt)
}

android {
    namespace = "dev.algospider.agent"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.algospider.agent"
        minSdk = 26
        // Modern Android target SDK: PRoot Rust tracer & loader live in nativeLibraryDir (W^X safe).
        targetSdk = 36
        versionCode = 3
        versionName = "2.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }

    kotlin { jvmToolchain(21) }

    packaging {
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/LICENSE"
            excludes += "/META-INF/LICENSE.md"
            excludes += "/META-INF/NOTICE"
            excludes += "/META-INF/NOTICE.md"
        }
    }

    signingConfigs {
        create("release") {
            val ksPath =
                System.getenv("BOTIX_KEYSTORE_PATH")
                    ?: System.getenv("ANTIGRAVITY_KEYSTORE_PATH")
                    ?: "${System.getProperty("user.home")}/.android/botix-release.jks"
            val ksFile = file(ksPath)
            if (ksFile.exists()) {
                storeFile = ksFile
                val storePw =
                    System.getenv("BOTIX_KEYSTORE_PASSWORD")
                        ?: System.getenv("ANTIGRAVITY_KEYSTORE_PASSWORD")
                        ?: ""
                val keyPw =
                    System.getenv("BOTIX_KEY_PASSWORD")
                        ?: System.getenv("ANTIGRAVITY_KEY_PASSWORD")
                        ?: storePw
                storePassword = storePw
                keyAlias =
                    System.getenv("BOTIX_KEY_ALIAS")
                        ?: System.getenv("ANTIGRAVITY_KEY_ALIAS")
                        ?: "botix-release"
                keyPassword = keyPw
            }
        }
    }

    buildTypes {
        release {
            val relConfig = signingConfigs.getByName("release")
            if (relConfig.storeFile?.exists() == true && !relConfig.storePassword.isNullOrEmpty()) {
                signingConfig = relConfig
            }
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-DEBUG"
        }
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    coreLibraryDesugaring(libs.desugar)

    implementation(project(":agent-kernel"))
    implementation(project(":llm-providers"))
    implementation(project(":workspace-git"))
    implementation(project(":terminal-engine"))
    implementation(project(":browser-engine"))
    implementation(project(":mcp-client"))
    implementation(project(":syntax-engine"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.material)

    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.datastore.preferences)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.tests.google.truth)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4.accessibility)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(libs.tests.google.truth)
}
