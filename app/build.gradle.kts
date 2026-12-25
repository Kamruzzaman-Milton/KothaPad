import java.util.Base64
import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

// Auto-restore workspace essentials (debug.keystore and .env) if imported from GitHub
val rootDebugKeystore = file("${rootDir}/debug.keystore")
val rootKeystoreBase64 = file("${rootDir}/debug.keystore.base64")
if (!rootDebugKeystore.exists() && rootKeystoreBase64.exists()) {
  try {
    val decoded = Base64.getMimeDecoder().decode(rootKeystoreBase64.readText().trim())
    rootDebugKeystore.writeBytes(decoded)
    println("[AutoRestore] Restored debug.keystore from debug.keystore.base64")
  } catch (e: Exception) {
    println("[AutoRestore] Warning: Failed to restore debug.keystore: ${e.message}")
  }
}

val rootEnv = file("${rootDir}/.env")
val rootEnvExample = file("${rootDir}/.env.example")
if (!rootEnvExample.exists()) {
  rootEnvExample.writeText("GEMINI_API_KEY=your_api_key_here\n")
}
if (!rootEnv.exists()) {
  try {
    rootEnv.writeText(rootEnvExample.readText())
    println("[AutoRestore] Restored .env from .env.example")
  } catch (e: Exception) {
    println("[AutoRestore] Warning: Failed to restore .env: ${e.message}")
  }
}

// Auto-restore debug.keystore.base64 and debug.keystore from SIGNING_KEY_BACKUP.txt
val backupKeyFile = file("${rootDir}/SIGNING_KEY_BACKUP.txt")
val base64KeyFile = file("${rootDir}/debug.keystore.base64")
val keystoreFile = file("${rootDir}/debug.keystore")

val persistentSigningKey = file("signing/persistent-debug.keystore.base64")
if (!persistentSigningKey.exists() && backupKeyFile.exists() && (!base64KeyFile.exists() || !keystoreFile.exists())) {
  try {
    val backupLines = backupKeyFile.readLines()
    val keyLine = backupLines.firstOrNull { it.startsWith("MIIK") }
    if (keyLine != null && keyLine.isNotBlank()) {
      val trimmed = keyLine.trim()
      if (!base64KeyFile.exists()) {
        base64KeyFile.writeText(trimmed)
        println("[AutoRestore] Restored debug.keystore.base64 from backup")
      }
      if (!keystoreFile.exists()) {
        val decoderClass = Class.forName("java.util.Base64")
        val getDecoderMethod = decoderClass.getMethod("getDecoder")
        val decoder = getDecoderMethod.invoke(null)
        val decodeMethod = decoder.javaClass.getMethod("decode", String::class.java)
        val decodedBytes = decodeMethod.invoke(decoder, trimmed) as ByteArray
        keystoreFile.writeBytes(decodedBytes)
        println("[AutoRestore] Restored debug.keystore directly from backup")
      }
    }
  } catch (e: Exception) {
    println("[AutoRestore] Warning: Failed to restore keystore: ${e.message}")
  }
}


plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.kothapad.zhntnp"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    ndk {
      abiFilters += listOf("arm64-v8a")
    }
  }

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
      isCrunchPngs = false
      isMinifyEnabled = false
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
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  sourceSets {
    getByName("main") {
      jniLibs.srcDirs("src/main/jniLibs")
    }
  }
  packaging {
    jniLibs {
      // Stores uncompressed, page-aligned native .so libraries (Android 12–16 / 16 KB page compatible).
      // For Style B packaging (JAR in app/libs/), place arm64-v8a .so files in app/src/main/jniLibs/arm64-v8a/.
      // Do NOT duplicate .so files there if placing a full sherpa-onnx-*.aar in app/libs/.
      useLegacyPackaging = false
    }
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.documentfile)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.work.runtime.ktx)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}

abstract class CopyApkTask : DefaultTask() {
  @get:InputFile
  abstract val sourceApk: RegularFileProperty

  @get:OutputFile
  abstract val targetApk: RegularFileProperty

  @TaskAction
  fun copyApk() {
    val src = sourceApk.get().asFile
    val dst = targetApk.get().asFile
    if (src.exists()) {
      src.copyTo(dst, overwrite = true)
      println("[Build] Copied fresh APK to ${dst.name}")
    }
  }
}

val copyApkToRootTask = tasks.register<CopyApkTask>("copyApkToRoot") {
  sourceApk.set(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk"))
  targetApk.set(layout.projectDirectory.file("../KothaPad.apk"))
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
  finalizedBy(copyApkToRootTask)
}

abstract class SyncPersistentKeystoreTask : DefaultTask() {
  @get:InputFile
  abstract val sourceBase64File: RegularFileProperty

  @get:OutputFile
  abstract val targetKeystoreFile: RegularFileProperty

  @get:Optional
  @get:OutputFile
  abstract val targetRootBase64File: RegularFileProperty

  @TaskAction
  fun sync() {
    val srcFile = sourceBase64File.get().asFile
    val rawBase64 = srcFile.readText().trim()
    if (rawBase64.isEmpty()) {
      throw GradleException(
        "Persistent keystore base64 source file is empty: ${srcFile.absolutePath}"
      )
    }

    val decodedBytes = Base64.getMimeDecoder().decode(rawBase64)
    val keystoreOut = targetKeystoreFile.get().asFile
    keystoreOut.parentFile?.mkdirs()
    if (!keystoreOut.exists() || !keystoreOut.readBytes().contentEquals(decodedBytes)) {
      keystoreOut.writeBytes(decodedBytes)
    }

    if (targetRootBase64File.isPresent) {
      val normalizedBase64 = rawBase64.replace("\\s+".toRegex(), "") + "\n"
      val rootBase64Out = targetRootBase64File.get().asFile
      rootBase64Out.parentFile?.mkdirs()
      if (!rootBase64Out.exists() || rootBase64Out.readText() != normalizedBase64) {
        rootBase64Out.writeText(normalizedBase64)
      }
    }
  }
}

val persistentBase64Ref = layout.projectDirectory.file("signing/persistent-debug.keystore.base64")
val rootDirLayout = rootProject.layout.projectDirectory
val usePersistentKeystore =
  persistentBase64Ref.asFile.exists() && persistentBase64Ref.asFile.readText().isNotBlank()

val syncPersistentKeystore = tasks.register<SyncPersistentKeystoreTask>("syncPersistentKeystore") {
  group = "build setup"
  description = "Syncs debug.keystore and root debug.keystore.base64 from the pinned persistent key."
  if (usePersistentKeystore) {
    sourceBase64File.set(persistentBase64Ref)
    targetRootBase64File.set(rootDirLayout.file("debug.keystore.base64"))
  } else {
    sourceBase64File.set(rootDirLayout.file("debug.keystore.base64"))
  }
  targetKeystoreFile.set(rootDirLayout.file("debug.keystore"))
}

tasks.matching {
  it.name == "preBuild" || it.name == "validateSigningDebug" || it.name == "packageDebug"
}.configureEach {
  dependsOn(syncPersistentKeystore)
}

