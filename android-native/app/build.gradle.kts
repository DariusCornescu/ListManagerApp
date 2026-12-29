import org.gradle.kotlin.dsl.implementation
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    id("com.google.devtools.ksp") version "2.1.0-1.0.29"
    kotlin("plugin.serialization") version "2.0.0"
}

android {
    val localProps = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    val secretsProps = Properties().apply {
        val f = project.file("secrets.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun prop(key: String): String? = secretsProps.getProperty(key) ?: localProps.getProperty(key)
    fun ensureTrailingSlash(url: String): String = if (url.endsWith("/")) url else "$url/"

    // Configure at build-time (NOT committed). Set one of:
    // - android-native/app/secrets.properties  (recommended)
    // - android-native/local.properties
    // Keys:
    //   LISTMANAGER_BASE_URL=http://192.168.x.x:8000/
    //   LISTMANAGER_BASE_URL=http://10.0.2.2:8000/   (emulator)
    //   LISTMANAGER_BASE_URL=https://listmanager-api.onrender.com/
    val baseUrl = ensureTrailingSlash(
        prop("LISTMANAGER_BASE_URL") ?: "https://listmanager-api.onrender.com/"
    )

    // Release signing and version, for builds sent to phones (DEPLOYMENT.md, "Android updates").
    // Read from the environment in CI, or from secrets.properties locally. Without a keystore the
    // release build stays unsigned, as before.
    fun setting(key: String): String? = System.getenv(key)?.takeIf { it.isNotBlank() } ?: prop(key)
    val releaseKeystore = setting("LISTMANAGER_KEYSTORE_PATH")
    // Each distributed build needs a higher versionCode, or phones won't treat it as an update.
    val versionCodeOverride = setting("LISTMANAGER_VERSION_CODE")?.let {
        it.toIntOrNull() ?: error("LISTMANAGER_VERSION_CODE must be a whole number")
    }
    // A tagged release names its build after the tag (2026.11.16); otherwise 2.0.<versionCode>.
    val versionNameOverride = setting("LISTMANAGER_VERSION_NAME")
    // Firebase project for the in-app update prompt (DEPLOYMENT.md, "Android updates"). All three
    // or none: without them Firebase never starts and the app does not check for updates.
    val firebaseKeys = listOf(
        "LISTMANAGER_FIREBASE_APP_ID", "LISTMANAGER_FIREBASE_API_KEY", "LISTMANAGER_FIREBASE_PROJECT_ID",
    )
    val firebase = firebaseKeys.associateWith { setting(it) }
    if (firebase.values.any { it != null } && firebase.values.any { it == null }) {
        error("Set all of ${firebaseKeys.joinToString()} or none of them")
    }

    namespace = "com.darius.listmanager"
    compileSdk = 36

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                fun required(key: String) = setting(key) ?: error("$key is required when LISTMANAGER_KEYSTORE_PATH is set")
                storeFile = file(releaseKeystore)
                storePassword = required("LISTMANAGER_KEYSTORE_PASSWORD")
                keyAlias = required("LISTMANAGER_KEY_ALIAS")
                keyPassword = required("LISTMANAGER_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        applicationId = "com.darius.listmanager.v2"
        // 26: variable fonts and the adaptive-only launcher icon need it.
        minSdk = 26
        targetSdk = 35
        versionCode = versionCodeOverride ?: 2
        versionName = versionNameOverride ?: versionCodeOverride?.let { "2.0.$it" } ?: "2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Expose base URL to app code without committing IPs
        buildConfigField("String", "BASE_URL", "\"$baseUrl\"")
        buildConfigField("String", "FIREBASE_APP_ID", "\"${firebase["LISTMANAGER_FIREBASE_APP_ID"].orEmpty()}\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"${firebase["LISTMANAGER_FIREBASE_API_KEY"].orEmpty()}\"")
        buildConfigField("String", "FIREBASE_PROJECT_ID", "\"${firebase["LISTMANAGER_FIREBASE_PROJECT_ID"].orEmpty()}\"")

        // The OAuth "Web application" client ID, not a secret: Google issues the ID token for it,
        // and the server accepts only tokens issued for it. It must equal the server's
        // GOOGLE_CLIENT_ID.
        val googleClientId = setting("LISTMANAGER_GOOGLE_CLIENT_ID")
            ?: "971486621873-u8b7oj3512aou6m6vsphcmre2je9tf26.apps.googleusercontent.com"
        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"$googleClientId\"")

        // App label; the "preview" build type overrides it so side-by-side
        // installs are distinguishable on the launcher.
        manifestPlaceholders["appLabel"] = "List Manager"
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // Side-by-side trial build: installs as a SEPARATE app next to the
        // normal one (different applicationId), so a new UI/feature can be
        // tried and uninstalled without touching the daily app.
        create("preview") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".preview"
            versionNameSuffix = "-preview"
            manifestPlaceholders["appLabel"] = "ListManager NOU"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "debug"
        }
    }
    testBuildType = "preview"
    // Compose UI tests render real screens under Robolectric, without a device.
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            // BackendContractE2ETest reads these. As inputs, a changed URL re-runs the tests
            // instead of Gradle calling them up to date.
            test.inputs.property("liveBackendUrl", providers.environmentVariable("LIVE_BACKEND_URL").orElse(""))
            test.inputs.property("requireLiveBackend", providers.environmentVariable("REQUIRE_LIVE_BACKEND").orElse(""))
        }
    }
    // CI runs lintPreview. Issues already in lint-baseline.xml are known debt; a new error fails
    // the build. Dependencies' own code is not linted, and release builds skip lintVital.
    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
        checkDependencies = false
        baseline = file("lint-baseline.xml")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    // extra dependencies
    implementation("androidx.navigation:navigation-compose:2.9.5")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.material:material-icons-extended:1.6.0")


    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit)
    // Native SQLite tests exercise Room persistence and rollback without a device.
    testImplementation("org.robolectric:robolectric:4.14.1")
    // Debug only: the host activity comes from the debug-only ui-test-manifest.
    testDebugImplementation(platform(libs.androidx.compose.bom))
    testDebugImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)


    // Room dependencies
    implementation("androidx.room:room-runtime:2.8.1")
    implementation("androidx.room:room-ktx:2.8.1")
    ksp("androidx.room:room-compiler:2.8.1")

    // In-app update prompt from Firebase App Distribution. Only release builds, which go to the
    // phones through Firebase, get the full SDK; elsewhere the API does nothing. Not for Play.
    implementation("com.google.firebase:firebase-appdistribution-api:16.0.0-beta21")
    releaseImplementation("com.google.firebase:firebase-appdistribution:16.0.0-beta21")

    // Coroutines (if not already added)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // Lifecycle (for ViewModels later)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-process:2.9.4")

    // Sign in with Google: the account picker, and reading the ID token it returns.
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // Retrofit for API calls
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.11.0")

    // Security for encrypted storage
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // OkHttp for networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // WorkManager
    implementation("androidx.work:work-runtime-ktx:2.9.0")

    // Kotlinx Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.0")

}
