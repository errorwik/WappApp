import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example.wapp"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.example.wapp"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    val appGsFile = file("google-services.json")
    val rootGsFile = file("${rootDir}/google-services.json")
    if (!appGsFile.exists() && rootGsFile.exists()) {
      rootGsFile.copyTo(appGsFile, overwrite = false)
    }
    val gsFile = listOf(appGsFile, rootGsFile)
      .firstOrNull { it.exists() }
    val gsText = gsFile?.readText().orEmpty()
    val extractedClientId =
      Regex(""""client_id"\s*:\s*"([^"]+)"\s*,\s*"client_type"\s*:\s*3""")
        .find(gsText)?.groupValues?.getOrNull(1)
        ?: Regex(""""client_type"\s*:\s*3\s*,\s*"client_id"\s*:\s*"([^"]+)"""")
          .find(gsText)?.groupValues?.getOrNull(1)
        ?: ""
    val extractedAppId =
      Regex(""""mobilesdk_app_id"\s*:\s*"([^"]+)"""")
        .find(gsText)?.groupValues?.getOrNull(1)
        ?: ""
    val extractedApiKey =
      Regex(""""current_key"\s*:\s*"([^"]+)"""")
        .find(gsText)?.groupValues?.getOrNull(1)
        ?: ""
    val extractedProjectId =
      Regex(""""project_id"\s*:\s*"([^"]+)"""")
        .find(gsText)?.groupValues?.getOrNull(1)
        ?: ""
    val extractedSenderId =
      Regex(""""project_number"\s*:\s*"([^"]+)"""")
        .find(gsText)?.groupValues?.getOrNull(1)
        ?: ""
    val extractedBucket =
      Regex(""""storage_bucket"\s*:\s*"([^"]+)"""")
        .find(gsText)?.groupValues?.getOrNull(1)
        ?: ""
    buildConfigField("String", "DEFAULT_WEB_CLIENT_ID", "\"$extractedClientId\"")
    buildConfigField("String", "FIREBASE_APP_ID", "\"$extractedAppId\"")
    buildConfigField("String", "FIREBASE_API_KEY", "\"$extractedApiKey\"")
    buildConfigField("String", "FIREBASE_PROJECT_ID", "\"$extractedProjectId\"")
    buildConfigField("String", "FIREBASE_GCM_SENDER_ID", "\"$extractedSenderId\"")
    buildConfigField("String", "FIREBASE_STORAGE_BUCKET", "\"$extractedBucket\"")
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
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    viewBinding = true
    buildConfig = true
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all {
        val preCachedRobolectricDir =
          file("/home/appuser/.m2/repository/org/robolectric/android-all-instrumented/16-robolectric-13921718-i7")
        if (preCachedRobolectricDir.exists()) {
          it.systemProperty("robolectric.offline", "true")
          it.systemProperty("robolectric.dependency.dir", preCachedRobolectricDir.absolutePath)
        }
      }
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

ksp {
  arg("room.schemaLocation", "$projectDir/schemas")
  arg("room.incremental", "true")
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.appcompat)
  implementation(libs.google.material)
  implementation(libs.androidx.constraintlayout)
  implementation(libs.androidx.recyclerview)
  implementation(libs.androidx.activity.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.gson)

  // Phase 2: Room Persistence with KSP
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.room.ktx)
  ksp(libs.androidx.room.compiler)

  // Phase 3: Firebase Auth, Firestore, Credential Manager, Biometric App Lock
  implementation(platform(libs.firebase.bom))
  implementation(libs.firebase.firestore)
  implementation(libs.firebase.auth)
  implementation(libs.androidx.credentials)
  implementation(libs.androidx.credentials.play.services)
  implementation(libs.googleid)
  implementation(libs.kotlinx.coroutines.play.services)
  implementation(libs.androidx.biometric)
  implementation(libs.play.services.auth)
  implementation(libs.okhttp)

  testImplementation(libs.junit)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.androidx.core)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
}
