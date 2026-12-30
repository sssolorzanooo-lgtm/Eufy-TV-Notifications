import java.io.File
import java.io.OutputStream
import java.net.URI
import java.security.DigestInputStream
import java.security.MessageDigest
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins {
  alias(libs.plugins.android.application)
}

// Version comes from CI (run number) so every release on main updates in place.
val buildNumber = (System.getenv("BUILD_NUMBER") ?: "1").toInt()

// Detect whether NDK + CMake 3.22.1 are installed (present in GitHub Actions, absent in AI Studio cloud container).
val hasNativeBuildTools =
  listOfNotNull(System.getenv("ANDROID_SDK_ROOT"), System.getenv("ANDROID_HOME"))
    .any { File(it, "cmake/3.22.1").exists() && File(it, "ndk").exists() }

android {
  namespace = "com.aistudio.eufytv.notifications"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.aistudio.eufytv.notifications"
    minSdk = 24
    targetSdk = 35
    versionCode = buildNumber
    versionName = "0.1.$buildNumber"

    // One APK for 64-bit ARM (SHIELD) and 32-bit ARM (many cheaper boxes, Chromecast with Google TV).
    ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }

    // Starts Node.js on 32-bit ARM; the node-bridge library does it on 64-bit.
    if (hasNativeBuildTools) {
      externalNativeBuild {
        cmake {
          abiFilters += "armeabi-v7a"
          arguments += "-DANDROID_STL=c++_shared"
        }
      }
    }
  }

  if (hasNativeBuildTools) {
    externalNativeBuild {
      cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
      }
    }
  }

  // The Node runtime is loaded from the app's native library folder, so keep libraries as real files.
  packaging { jniLibs { useLegacyPackaging = true } }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures { buildConfig = true }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// Bundles bridge/ (the Eufy connection, run by the embedded Node.js) into the app's assets.
abstract class BundleBridgeTask : DefaultTask() {
  @get:InputDirectory abstract val bridgeDir: DirectoryProperty

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val srcDir: DirectoryProperty

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val packageJson: RegularFileProperty

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val packageLockJson: RegularFileProperty

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val buildScript: RegularFileProperty

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @get:Inject abstract val execOperations: ExecOperations

  @TaskAction
  fun bundle() {
    val targetDir = outputDir.get().asFile.resolve("eufy-bridge")
    val windows = System.getProperty("os.name").lowercase().contains("windows")
    val shell = if (windows) listOf("cmd", "/c") else listOf("sh", "-c")
    execOperations.exec {
      workingDir = bridgeDir.get().asFile
      commandLine(shell + "npm ci --no-audit --no-fund && node build.mjs \"${targetDir.absolutePath}\"")
    }
  }
}

val bundleBridge by
  tasks.registering(BundleBridgeTask::class) {
    val dir = rootProject.file("bridge")
    bridgeDir.set(dir)
    srcDir.set(dir.resolve("src"))
    packageJson.set(dir.resolve("package.json"))
    packageLockJson.set(dir.resolve("package-lock.json"))
    buildScript.set(dir.resolve("build.mjs"))
    outputDir.set(layout.buildDirectory.dir("generated/bridge"))
  }

// Node.js for 32-bit ARM, from the nodejs-mobile project's npm package. MIT licensed.
// Its last release is Node 18; no newer Node has been published for 32-bit Android.
abstract class FetchNode32Task : DefaultTask() {
  @get:Input abstract val downloadUrl: Property<String>

  @get:Input abstract val expectedSha256: Property<String>

  @get:OutputFile abstract val archiveFile: RegularFileProperty

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @get:Inject abstract val archiveOperations: ArchiveOperations

  @get:Inject abstract val fileSystemOperations: FileSystemOperations

  @TaskAction
  fun fetch() {
    val file = archiveFile.get().asFile
    val url = downloadUrl.get()
    val sha256 = expectedSha256.get()
    fun checksum() =
      MessageDigest.getInstance("SHA-256").let { md ->
        file.inputStream().use { DigestInputStream(it, md).copyTo(OutputStream.nullOutputStream()) }
        md.digest().joinToString("") { "%02x".format(it) }
      }
    if (!file.exists() || checksum() != sha256) {
      file.parentFile.mkdirs()
      URI(url).toURL().openStream().use { input -> file.outputStream().use { input.copyTo(it) } }
      check(checksum() == sha256) { "The Node.js download doesn't match its checksum: $url" }
    }
    fileSystemOperations.copy {
      from(archiveOperations.tarTree(file)) {
        include("package/android/libnode/bin/armeabi-v7a/libnode.so")
      }
      into(outputDir)
      eachFile { path = "armeabi-v7a/$name" }
      includeEmptyDirs = false
    }
  }
}

val fetchNode32 by
  tasks.registering(FetchNode32Task::class) {
    downloadUrl.set(
      "https://registry.npmjs.org/nodejs-mobile-react-native/-/nodejs-mobile-react-native-18.20.4.tgz"
    )
    expectedSha256.set("abd4b954dc69ddedb57c1e44906e84ffe7cbb21674faf43c85fa60257122bd12")
    archiveFile.set(layout.buildDirectory.file("downloads/nodejs-mobile-18.20.4.tgz"))
    outputDir.set(layout.buildDirectory.dir("generated/node32"))
  }

androidComponents {
  onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(bundleBridge, BundleBridgeTask::outputDir)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(fetchNode32, FetchNode32Task::outputDir)
  }
}

dependencies {
  // Node.js for Android (in-process, arm64) and its loader. MIT licensed.
  implementation("io.github.fellow99:node-bridge:0.2.0")
  runtimeOnly("io.github.fellow99:node-runtime:24.22.1")
  // QR code for signing in from a phone.
  implementation("com.google.zxing:core:3.5.3")
  implementation("androidx.core:core-ktx:1.15.0")
  implementation("androidx.appcompat:appcompat:1.7.0")
  implementation("androidx.preference:preference-ktx:1.2.1")
  // Checks GitHub releases for a new version and installs it. MIT licensed.
  implementation("io.github.adam-stott-dev:android-app-auto-update:1.1.1")
}
