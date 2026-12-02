plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.openapi)
}

// Push needs a Firebase project's google-services.json (see README). Without the file the plugin is
// not applied and the app builds and runs with push off; with it, the plugin turns the file into
// the resources Firebase reads at start-up. The file is gitignored: it names the owner's project.
if (file("google-services.json").exists()) {
    apply(plugin = libs.plugins.google.services.get().pluginId)
}

// A setting comes from a Gradle property (-Pdineos.x=..., or ~/.gradle/gradle.properties) or,
// failing that, an environment variable (CI secrets). Nothing secret is ever in the repo.
fun setting(property: String, env: String): Provider<String> =
    providers.gradleProperty(property).orElse(providers.environmentVariable(env))
        .map { it.trim() }.filter { it.isNotEmpty() }

// Where the API lives. Debug defaults to the emulator's name for the computer it runs on, so a
// debug build talks to `docker compose up` with no setup (a real phone passes -Pdineos.apiUrl).
// Release has no usable default: a signed release must be given the production https URL; an
// unsigned local/CI release gets a placeholder host that cannot resolve.
val apiUrlSetting = setting("dineos.apiUrl", "DINEOS_API_URL")
val debugApiUrl = apiUrlSetting.orElse("http://10.0.2.2:8000/")
val releaseApiUrl = apiUrlSetting.orElse("https://api.example.invalid/")

// Release signing: all four settings or none. None = an unsigned release APK (CI check, local R8 run).
val keystorePath = setting("dineos.keystore.path", "DINEOS_KEYSTORE_PATH")
val keystorePassword = setting("dineos.keystore.password", "DINEOS_KEYSTORE_PASSWORD")
val releaseKeyAlias = setting("dineos.key.alias", "DINEOS_KEY_ALIAS")
val releaseKeyPassword = setting("dineos.key.password", "DINEOS_KEY_PASSWORD")
val signRelease = keystorePath.isPresent && keystorePassword.isPresent &&
    releaseKeyAlias.isPresent && releaseKeyPassword.isPresent

// Play needs versionCode to rise on every upload. CI passes the run number; locally it is the
// commit count (needs full git history, so CI checks out with fetch-depth: 0).
val gitCommitCount = providers.exec {
    commandLine("git", "rev-list", "--count", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim() }.filter { it.toIntOrNull() != null }
val generatedApi = layout.buildDirectory.dir("generated/openapi")

android {
    namespace = "dev.dineos.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.dineos.app"
        minSdk = 26
        targetSdk = 36
        versionCode = setting("dineos.versionCode", "DINEOS_VERSION_CODE").orElse(gitCommitCount).orNull?.toInt() ?: 1
        versionName = setting("dineos.versionName", "DINEOS_VERSION_NAME").getOrElse("0.1.0")
    }
    signingConfigs {
        if (signRelease) {
            create("release") {
                storeFile = file(keystorePath.get())
                storePassword = keystorePassword.get()
                keyAlias = releaseKeyAlias.get()
                keyPassword = releaseKeyPassword.get()
            }
        }
    }
    buildTypes {
        debug {
            buildConfigField("String", "API_URL", "\"${debugApiUrl.get()}\"")
        }
        release {
            buildConfigField("String", "API_URL", "\"${releaseApiUrl.get()}\"")
            if (signRelease) signingConfig = signingConfigs.getByName("release")
            // R8 shrinks and obfuscates, and drops unused resources. No rules of our own: every
            // library that needs them (Retrofit, kotlinx-serialization, Room, Hilt, WorkManager,
            // OkHttp) ships its own consumer rules inside its artifact, and the generated API
            // client is plain interfaces and @Serializable data classes those rules already
            // cover. Add a proguard-rules.pro here the day something actually breaks.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
        // What `release` runs (R8, no debugger, no JIT-only startup) but signed with the debug key
        // and allowed to reach the dev API over http, so cold start can be measured on an emulator.
        // Never shipped: Play builds are `release`.
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            buildConfigField("String", "API_URL", "\"${debugApiUrl.get()}\"")
        }
        // `benchmark` without R8, for recording the baseline profile: the profile has to name the
        // app's classes as written, and R8 rewrites them to a, b, c. R8 maps the rules onto its
        // own names when it builds the real release. See docs/baseline-profile.md.
        create("capture") {
            initWith(getByName("benchmark"))
            isMinifyEnabled = false
            isShrinkResources = false
            matchingFallbacks += "release"
        }
    }
    sourceSets.getByName("capture").manifest.srcFile("src/benchmark/AndroidManifest.xml")
    // Robolectric reads the app's real strings, fonts and drawables in the Compose UI tests.
    testOptions { unitTests.isIncludeAndroidResources = true }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].kotlin.directories.add(generatedApi.get().dir("src/main/kotlin").asFile.path)
}

// The API client is generated from the backend's OpenAPI spec (contract/openapi.json, copied
// from the DineOS repo by scripts/sync-contract.sh), so a renamed field breaks the build
// here instead of failing at runtime on a phone.
openApiGenerate {
    generatorName = "kotlin"
    // A file: URI, not a path: the spec parser reads "C:\..." as a URL scheme on Windows.
    inputSpec = layout.projectDirectory.file("../contract/openapi.json").asFile.toURI().toString()
    outputDir = generatedApi.get().asFile.path
    apiPackage = "dev.dineos.api"
    modelPackage = "dev.dineos.api.model"
    configOptions = mapOf(
        "library" to "jvm-retrofit2",
        "serializationLibrary" to "kotlinx_serialization",
        "useCoroutines" to "true",
        "dateLibrary" to "string",
    )
    // Only the endpoints the app uses; the rest of the API is the web dashboard's.
    // No ApiClient or adapters: the app builds its own Retrofit. CollectionFormats is the one
    // support file the generated interfaces import.
    globalProperties = mapOf("apis" to "Auth,Checklists,Orders,Receipts,Inventory,Scheduling,Devices,Alerts,Menu,Customers,Restaurant", "models" to "", "supportingFiles" to "CollectionFormats.kt")
    generateApiTests = false
    generateModelTests = false
}
// A signed release must not ship pointing at the placeholder, the emulator host, or plain http.
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst {
        if (signRelease) {
            val url = releaseApiUrl.get()
            check(apiUrlSetting.isPresent && url.startsWith("https://")) {
                "A signed release needs -Pdineos.apiUrl (or DINEOS_API_URL) set to an https:// URL; got '$url'."
            }
        }
    }
}
// Generate before anything compiles or processes annotations.
tasks.named("preBuild") { dependsOn("openApiGenerate") }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)

    implementation(libs.hilt.android)
    implementation(libs.hilt.navigation.compose)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.work.runtime)
    implementation(libs.datastore)

    implementation(libs.retrofit)
    implementation(libs.retrofit.serialization)
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse) // the live order feed (Server-Sent Events)
    implementation(libs.serialization.json)
    implementation(libs.coroutines.android)

    // Scan: CameraX through its controller (preview, focus and capture in one object), and Coil
    // to show the receipt photo from its presigned URL. coil-svg because the demo seed's
    // receipts are drawn as SVG.
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.exifinterface)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.coil.svg)

    // Push: Firebase Cloud Messaging only. The BoM pins the version.
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
    // Compose UI tests on the JVM: Robolectric stands in for the device, so they run with the
    // unit tests and in CI without an emulator.
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    debugImplementation(libs.compose.ui.test.manifest)
}
