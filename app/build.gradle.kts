import java.io.IOException
import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.roborazzi)
}

/**
 * What the voice's ear needs: sherpa-onnx, which isn't on Maven, and its speech model. Both Apache 2.0. Fetched once, and
 * only used if it's exactly what was tested. `ear.source` can name another place that has them.
 */
abstract class Ear : DefaultTask() {
    /** File, SHA-256 and address. */
    @get:Input abstract val files: ListProperty<List<String>>
    @get:Input @get:Optional abstract val source: Property<String>
    @get:OutputDirectory abstract val folder: DirectoryProperty

    private fun sum(f: File) = MessageDigest.getInstance("SHA-256").let { d -> f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }; d.digest().joinToString("") { "%02x".format(it) } }

    @TaskAction fun fetch() {
        for ((name, sha, address) in files.get()) {
            val file = folder.get().file(name).asFile
            if (file.exists() && sum(file) == sha) continue
            val part = File(file.path + ".part").apply { parentFile.mkdirs() }
            for (from in listOfNotNull(source.orNull?.let { "$it/${file.name}" }, address)) try {
                logger.lifecycle("Fetching ${file.name} from ${URI(from).host ?: from}")
                URI(from).toURL().openStream().use { i -> part.outputStream().use(i::copyTo) }
                break
            } catch (e: IOException) { logger.lifecycle("  ${e.message}") }
            check(part.exists() && sum(part) == sha) { "${file.name} isn't the one that was tested" }
            file.delete(); check(part.renameTo(file))
        }
    }
}
val ear = tasks.register<Ear>("ear") {
    val model = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/d42f2d9f7ca24806fb667456a18a9f1b60f70d16"
    files = listOf(
        listOf("sherpa-onnx-2.0.4.aar", "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc", "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar"),
        listOf("model/ear/encoder.int8.onnx", "3810755ce7c3ab26b42a8bcf39d191308fa27fb0f53358823ba46141d03b7eb3", "$model/encoder-epoch-99-avg-1.int8.onnx"),
        listOf("model/ear/decoder.int8.onnx", "21e2a2acd961b3ac72f55be2f10f1a285e1b0b0ba010d7c0b6eab141411b163c", "$model/decoder-epoch-99-avg-1.int8.onnx"),
        listOf("model/ear/joiner.int8.onnx", "e085d73b593cf9b0707f370dbd656d58327d3fe36d80d849202ef81df02cb01e", "$model/joiner-epoch-99-avg-1.int8.onnx"),
        listOf("model/ear/tokens.txt", "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb", "$model/tokens.txt"))
    source = providers.gradleProperty("ear.source")
    // Not in build/: a clean build shouldn't fetch 100 MB again.
    folder = layout.projectDirectory.dir("ear")
}

android {
    namespace = "codes.noli.sniffreader"
    compileSdk = 37

    defaultConfig {
        applicationId = "codes.noli.sniffreader"
        minSdk = 30
        // Not 37 yet: from there on Android asks before an app may talk to a server at home.
        targetSdk = 36
        // The tag of a release is this with a "v" in front.
        versionName = "1.1.0"
        // Google Play wants a higher code for every upload. The build goes up when a version is uploaded again, and
        // starts over with the next one. 1.2.3 with build 4 has the code 1020304.
        val build = 1
        versionCode = versionName!!.split('.').map { it.toInt() }.let { (major, minor, patch) -> (major * 10_000 + minor * 100 + patch) * 100 + build }
    }
    buildTypes {
        // Its own app, so it can be tested next to the real one.
        debug { applicationIdSuffix = ".debug"; ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") } }
        release {
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Exercise release code and shrinking on x86-64 without translating ARM ONNX instructions.
        // Use a separate application ID and debug signing key.
        create("emulator") {
            initWith(getByName("release"))
            applicationIdSuffix = ".emulator"
            signingConfig = signingConfigs.getByName("debug")
            ndk { abiFilters.clear(); abiFilters += "x86_64" }
        }
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "3g"; it.maxParallelForks = 4
                // Robolectric gets its Android versions by itself. Not from Maven Central either, see settings.gradle.kts.
                it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            }
        }
    }
    sourceSets["debug"].assets.srcDir("$projectDir/schemas") // For the migration test.
    androidResources { noCompress += "onnx" } // Read straight from the APK.
    packaging { jniLibs.excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so"); resources.excludes += setOf("META-INF/*.version", "META-INF/LICENSE*", "META-INF/NOTICE*") }
}

val licenseFiles = rootProject.files("LICENSE", "NOTICE")
val licenseAssets = tasks.register<Sync>("licenseAssets") {
    from(licenseFiles) { into("licenses") }
    into(layout.buildDirectory.dir("generated/licenseAssets"))
}
tasks.named("preBuild") { dependsOn(licenseAssets) }
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/licenseAssets").get().asFile)
android.sourceSets["main"].assets.srcDir(files(ear.map { it.folder.dir("model") }).builtBy(ear))

roborazzi { outputDir.set(file("src/test/screenshots")) }

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    coreLibraryDesugaring(libs.desugar)
    implementation(libs.core.ktx)
    implementation(libs.core.splashscreen)
    implementation(libs.activity.compose)
    implementation(libs.fragment)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.lifecycle.viewmodel)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.datastore)
    implementation(libs.work)
    implementation(libs.futures)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.jsoup) // Readium brings it along; we use it to find KOReader's places.
    implementation(libs.androidx.webkit)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.okhttp)
    implementation(files(ear.map { it.folder.file("sherpa-onnx-2.0.4.aar") }).builtBy(ear))
    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)
    implementation(libs.readium.navigator)
    implementation(libs.readium.opds)

    testImplementation(libs.junit)
    testImplementation(libs.room.testing)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.work.testing)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    debugImplementation(libs.compose.ui.test.manifest)
}
