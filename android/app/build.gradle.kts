plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.varco.vpn"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.varco.vpn"
        minSdk = 24
        targetSdk = 35
        versionCode = (System.getenv("VARCO_BUILD") ?: "1").toInt()
        versionName = "0.1." + (System.getenv("VARCO_BUILD") ?: "0")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // Chiave di firma per le versioni di prova installate a mano.
        // Prima di pubblicare sul Play Store sostituirla con una chiave privata (vedi README).
        create("varco") {
            storeFile = rootProject.file("keystore/varco-test.jks")
            storePassword = "varco-test"
            keyAlias = "varco"
            keyPassword = "varco-test"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("varco")
        }
        debug {
            signingConfig = signingConfigs.getByName("varco")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { jniLibs { useLegacyPackaging = true; excludes += "lib/x86/**" } }
}

dependencies {
    implementation("com.wireguard.android:tunnel:1.0.20230706")
    // Tor ufficiale per Android (Guardian Project, licenza BSD) per "Tor da solo"
    implementation("info.guardianproject:tor-android:0.4.8.17.2")
    implementation("info.guardianproject:jtorctl:0.4.5.7")
    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}
