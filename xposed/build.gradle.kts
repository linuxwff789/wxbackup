import java.util.Properties
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

import java.io.File
import java.util.Base64

val keystoreProps = Properties().apply {
    val f = file("../keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val localStoreFile = keystoreProps.getProperty("storeFile") ?: "../release.keystore"
val localStorePassword = keystoreProps.getProperty("storePassword") ?: ""
val localKeyAlias = keystoreProps.getProperty("keyAlias") ?: "wxhook"
val localKeyPassword = keystoreProps.getProperty("keyPassword") ?: ""

android {
    namespace = "com.nous.wxhook.xposed"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nous.wxhook.xposed"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            val ciKeystoreB64 = System.getenv("KEYSTORE_BASE64")
            if (ciKeystoreB64 != null) {
                val tmpFile = File.createTempFile("release", ".keystore")
                tmpFile.deleteOnExit()
                tmpFile.writeBytes(Base64.getDecoder().decode(ciKeystoreB64))
                storeFile = tmpFile
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: ""
                keyPassword = System.getenv("KEY_PASSWORD") ?: ""
            } else {
                storeFile = file(localStoreFile)
                storePassword = localStorePassword
                keyAlias = localKeyAlias
                keyPassword = localKeyPassword
            }
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }


    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // libsilkdec.so 是可执行文件（不是库），需要解压到 nativeLibraryDir 才能 exec
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(project(":shared"))

    // Xposed API (compileOnly — provided at runtime by LSPosed)
    compileOnly("de.robv.android.xposed:api:82")
    compileOnly("de.robv.android.xposed:api:82:sources")

    // AndroidX
    implementation("androidx.core:core-ktx:1.15.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // DexKit: 运行时按字符串/特征查找混淆类（WeKit 同款）
    implementation("org.luckypray:dexkit:2.2.0")
}
