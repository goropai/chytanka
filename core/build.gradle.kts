plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    api(libs.jsoup)
    api(libs.coroutines.core)
    api(libs.serialization.json)
    api(libs.okhttp)
    implementation(libs.anthropic)
    testImplementation(kotlin("test"))
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation("org.apache.pdfbox:pdfbox:2.0.37")
}

// Розбір PDF спільний: в Android це pdfbox-android, а тести на ПК компілюють той самий файл проти Apache PDFBox.
val pdfExtractForTests by tasks.registering(Copy::class) {
    from("../app/src/main/kotlin/io/github/goropai/chytanka/pdf/PdfExtract.kt")
    into(layout.buildDirectory.dir("generated/pdfExtract"))
    filter { it.replace("com.tom_roush.", "org.apache.") }
}
kotlin.sourceSets.named("test") { kotlin.srcDir(pdfExtractForTests) }
tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1200m"
    maxParallelForks = 2
    systemProperty("java.util.concurrent.ForkJoinPool.common.parallelism", "3")
    // Необов'язковий каталог справжніх книг: -PbooksDir=E:/Books
    providers.gradleProperty("booksDir").orNull?.let { systemProperty("booksDir", it) }
    providers.gradleProperty("keepDir").orNull?.let { systemProperty("keepDir", it) }
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
