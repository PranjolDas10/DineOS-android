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

// Where the API lives. The default is the emulator's name for the computer it runs on, so a
// debug build talks to `docker compose up` with no setup. A real phone or a release build
// passes -Pdineos.apiUrl=https://...
val apiUrl = providers.gradleProperty("dineos.apiUrl").orElse("http://10.0.2.2:8000/")
val generatedApi = layout.buildDirectory.dir("generated/openapi")

android {
    namespace = "dev.dineos.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.dineos.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "API_URL", "\"${apiUrl.get()}\"")
    }
    buildTypes {
        release {
            // R8 shrinks and obfuscates, and drops unused resources. No rules of our own: every
            // library that needs them (Retrofit, kotlinx-serialization, Room, Hilt, WorkManager,
            // OkHttp) ships its own consumer rules inside its artifact, and the generated API
            // client is plain interfaces and @Serializable data classes those rules already
            // cover. Add a proguard-rules.pro here the day something actually breaks.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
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
    globalProperties = mapOf("apis" to "Auth,Checklists,Orders,Receipts,Inventory,Scheduling,Devices,Alerts,Menu", "models" to "", "supportingFiles" to "CollectionFormats.kt")
    generateApiTests = false
    generateModelTests = false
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
