plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Explicit opt-in for the isolated Max UI review package; ordinary builds use
// their original IDs. The trial never enables a production variant.
val maxDebugTrial = providers.gradleProperty("maxDebugTrial").map { it == "true" }.orElse(false).get()
val maxStoreTrial = providers.gradleProperty("maxStoreTrial").map { it == "true" }.orElse(false).get()
require(!maxStoreTrial || maxDebugTrial) { "Store trial must use the isolated Max package" }

android {
    namespace = "com.shomer.email"
    compileSdk = 34

    defaultConfig {
        // minSdk 23: androidx.security-crypto (encrypted credential storage) requires API 23+.
        minSdk = 23
        targetSdk = 34
        versionCode = if (maxDebugTrial) 14 else 13
        versionName = if (maxDebugTrial) "0.2.0-debug" else "0.1.12"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Four installable editions. Each supplies a separate FlavorConfig.kt
    // (src/<flavor>/java/...) and applicationId. See the privacy matrix in README.md.
    flavorDimensions += "policy"
    productFlavors {
        create("kosher") {
            dimension = "policy"
            applicationId = "com.shomer.email"
            resValue("string", "app_name", "D-Mail Kosher")
        }
        create("plus") {
            dimension = "policy"
            applicationId = "com.shomer.email.plus"
            resValue("string", "app_name", "D-Mail Plus")
        }
        create("pro") {
            dimension = "policy"
            applicationId = "com.shomer.email.pro"
            resValue("string", "app_name", "D-Mail Pro")
        }
        create("gefilte") {
            dimension = "policy"
            applicationId = if (maxDebugTrial) "com.shomer.email.gefilte.debug" else "com.shomer.email.gefilte"
            resValue("string", "app_name", if (maxDebugTrial) "D-Mail Max Debug" else "D-Mail Max")
        }
    }

    // Release signing is injected by CI (see .github/workflows/build.yml).
    // If no keystore env vars are present, release builds are unsigned and CI skips them.
    val keystorePath = System.getenv("KEYSTORE_FILE") ?: "/tmp/release.keystore"
    val hasKeystore = !maxDebugTrial && System.getenv("KEYSTORE_PASSWORD") != null && file(keystorePath).exists()

    signingConfigs {
        // CI explicitly creates this disposable debug-only key in its temp
        // directory. Never infer its location from Gradle's default user home.
        if (maxDebugTrial) {
            providers.gradleProperty("maxDebugTrialKeystore").orNull?.let { path ->
                getByName("debug") {
                    storeFile = file(path)
                    storePassword = "android"
                    keyAlias = "androiddebugkey"
                    keyPassword = "android"
                    storeType = "JKS"
                }
            }
        }
        if (hasKeystore) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // The approved temporary Store trial must never be debuggable
            // when signed with the regular Shomer certificate.
            if (maxStoreTrial) isDebuggable = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasKeystore) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.graphicsMode", "NATIVE")
            System.getenv("SHOTS_DIR")?.let { d -> it.systemProperty("shots.dir", d) }
        }
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/LICENSE.md",
            "META-INF/NOTICE", "META-INF/NOTICE.txt", "META-INF/NOTICE.md",
            "META-INF/DEPENDENCIES"
        )
    }
}

androidComponents {
    beforeVariants { variant ->
        if (maxDebugTrial && (variant.buildType != "debug" ||
                ("policy" to "gefilte") !in variant.productFlavors)) {
            variant.enable = false
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Jakarta Mail (javax.mail) Android build: IMAP + SMTP.
    // Chosen for its lazy IMAP fetching: reading only text parts means
    // attachment bytes are never requested from the server at all.
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")

    // Parse reader HTML without loading network resources, then emit only our own markup.
    implementation("org.jsoup:jsoup:1.24.1")
    // Route remote raster fetching through a DNS policy applied to the actual connection.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
