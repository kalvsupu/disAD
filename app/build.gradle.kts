import java.util.Properties

// ============================================================================
//  disAD 鈥斺€?妯″潡鏋勫缓鑴氭湰
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 浠撳簱閲屾病鏈夋斁 keystore锛歝lone 涓嬫潵鐨勪汉涔熻兘鐩存帴鏋勫缓锛堜骇鍑烘湭绛惧悕鍖咃紝
// 鐢?Android Studio 鎴栬嚜宸辩殑 debug key 绛惧悕鍗冲彲锛夈€?
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val devStore = localProps.getProperty("DEV_STORE_FILE") ?: "disad-dev.keystore"
val devStorePass = localProps.getProperty("DEV_STORE_PASSWORD") ?: "android"
val devKeyAlias = localProps.getProperty("DEV_KEY_ALIAS") ?: "disad"
val devKeyPass = localProps.getProperty("DEV_KEY_PASSWORD") ?: "android"
val hasLocalKey = file(devStore).exists()

// 2026-12 娴嬭瘯鐢細-PnodeclTest=true 鍑轰竴涓彲涓庡師鐗堝苟瀛樼殑銆屽幓澹版槑娴嬭瘯鐗堛€?
// 锛堢嫭绔嬪寘鍚嶃€侀粦鑹插浘鏍囥€佹爣绛惧甫銆屽幓澹版槑娴嬭瘯鐗堛€嶏級锛屼笉甯﹁繖涓弬鏁板氨鏄甯稿彂甯冨寘銆?
val nodeclTest = (project.findProperty("nodeclTest") as String?)?.toBoolean() ?: false

android {
    namespace = "com.kalvsupu.disad"
    compileSdk = 34
    // build-tools 35 鐨?zipalign 鏀寔 -P 16锛氳鏈帇缂╃殑 .so 鎸?16KB 椤靛榻?
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = if (nodeclTest) "com.disad.nodecl" else "com.disad"
        minSdk = 26          // Android 8.0
        targetSdk = 34       // Android 14
        // 鍙墦 arm64锛歺86/x86_64 浼氶澶栧崰 40MB锛岃€岀湡鏈洪兘鏄?arm64
        ndk { abiFilters += listOf("arm64-v8a") }
        versionCode = 84
        versionName = if (nodeclTest) "2.7.5-nodecl" else "2.7.5"
        manifestPlaceholders["appLabel"] = if (nodeclTest) "@string/app_name_nodecl" else "@string/app_name"
        manifestPlaceholders["appIcon"] = if (nodeclTest) "@drawable/ic_launcher_black" else "@drawable/ic_launcher"
    }

    signingConfigs {
        // 浠呬緵鏈湴/娴嬭瘯浣跨敤锛氶粯璁ゅ彛浠ゆ槸 Android debug keystore 鐨勫叕寮€绾﹀畾鍊笺€?
        if (hasLocalKey) {
            create("localSign") {
                storeFile = file(devStore)
                storePassword = devStorePass
                keyAlias = devKeyAlias
                keyPassword = devKeyPass
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            if (hasLocalKey) signingConfig = signingConfigs.getByName("localSign")
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            if (hasLocalKey) signingConfig = signingConfigs.getByName("localSign")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = false
        viewBinding = false
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // 绾郴缁?API 瀹炵幇锛屼笉寮曞叆浠讳綍骞垮憡/缁熻/缃戠粶 SDK
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.22")
    // OCR 鍏滃簳锛歰nnxruntime锛堜粎 arm64锛? 10.4MB 涓枃璇嗗埆妯″瀷锛坅ssets/ocr/rec.onnx锛?
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    // 鍙€夛細Shizuku锛堟棤闅滅璁剧疆琚郴缁熷叧鎺夋椂鍐欏洖锛涘彧鐢ㄥ埌 api 涓?provider锛屼笉鎵撳寘鍏舵湰浣擄級
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // 绾?JVM 鍗曞厓娴嬭瘯锛堢増鏈瘮杈冦€佹洿鏂版鏌ユ牳蹇冦€佹棤闅滅鎭㈠绛栫暐銆佸啓鍥炰繚鎶わ級
    testImplementation("junit:junit:4.13.2")
}
