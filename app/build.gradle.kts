import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Ключ підпису зберігається поза репозиторієм: keystore.properties (storeFile, storePassword, keyAlias, keyPassword).
val signing = Properties().apply { rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }

android {
    namespace = "io.github.goropai.chytanka"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "io.github.goropai.chytanka"
        minSdk = 26
        // 34: з targetSdk 35 Android обмежує фонові служби передавання даних шістьма годинами на добу, а переклад великої книги може тривати довше.
        targetSdk = 34
        versionCode = 11
        versionName = "0.2.0"
        buildConfigField("String", "UPDATE_REPO", "\"goropai/chytanka\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        if (signing.isNotEmpty()) create("release") {
            storeFile = file(signing.getProperty("storeFile")); storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias"); keyPassword = signing.getProperty("keyPassword")
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug"; versionNameSuffix = "-debug" }
        release { isMinifyEnabled = false; signingConfig = signingConfigs.findByName("release") }
    }
    // Перевірка розпізнавання на пристрої читає ті самі тестові книги, що й ручне тестування.
    sourceSets { getByName("androidTest").assets.directories.add("../qa/books") }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging.resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1,DEPENDENCIES,LICENSE*,NOTICE*,INDEX.LIST}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
}

dependencies {
    implementation(project(":core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(libs.lifecycle.compose)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.mlkit.translate)
    implementation(libs.pdfbox.android)
    implementation(libs.tesseract)
    implementation(libs.libarchive)
    implementation(libs.coil.compose)
    implementation(libs.coroutines.android)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.junit)
}
