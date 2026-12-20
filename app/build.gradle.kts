plugins {
    alias(libs.plugins.android)

    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
    alias(libs.plugins.ksp)
}
android {
    namespace="dev.listva"
    compileSdk=37
    defaultConfig {
        applicationId="dev.listva"
        minSdk=33
        targetSdk=37
        versionCode=3
        versionName="1.0.1"
        testInstrumentationRunner="androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose=true; buildConfig=true }
    compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }

    val signing = mapOf(
        "LISTVA_RELEASE_KEYSTORE" to providers.environmentVariable("LISTVA_RELEASE_KEYSTORE").orNull,
        "LISTVA_RELEASE_STORE_PASSWORD" to providers.environmentVariable("LISTVA_RELEASE_STORE_PASSWORD").orNull,
        "LISTVA_RELEASE_KEY_ALIAS" to providers.environmentVariable("LISTVA_RELEASE_KEY_ALIAS").orNull,
        "LISTVA_RELEASE_KEY_PASSWORD" to providers.environmentVariable("LISTVA_RELEASE_KEY_PASSWORD").orNull
    )
    val releaseSigning = if (signing.values.any { it != null }) {
        val missing = signing.filterValues { it.isNullOrBlank() }.keys
        require(missing.isEmpty()) { "Missing release signing variables: ${missing.joinToString()}" }
        val keystore = rootProject.file(requireNotNull(signing["LISTVA_RELEASE_KEYSTORE"]))
        require(keystore.isFile) { "LISTVA_RELEASE_KEYSTORE must point to a keystore file" }
        signingConfigs.create("publication") {
            storeFile = keystore
            storePassword = signing["LISTVA_RELEASE_STORE_PASSWORD"]
            keyAlias = signing["LISTVA_RELEASE_KEY_ALIAS"]
            keyPassword = signing["LISTVA_RELEASE_KEY_PASSWORD"]
        }
    } else {
        val password = rootProject.file("private/key.properties.secret")
        if (password.isFile) signingConfigs.create("localTest") {
            storeFile = rootProject.file("private/test.jks")
            storePassword = password.readText().trim()
            keyAlias = "listva"
            keyPassword = storePassword
        } else null
    }
    buildTypes {
        debug { applicationIdSuffix=".debug" }
        release {
            signingConfig = releaseSigning
            isMinifyEnabled=true
            isShrinkResources=true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}
ksp { arg("room.schemaLocation","$projectDir/schemas") }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.room:room-ktx:2.7.2")
    implementation("androidx.room:room-runtime:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.05.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}




