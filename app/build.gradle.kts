plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.euler.catalog"
    compileSdk = 34
    lint { disable += "ExpiredTargetSdkVersion"; checkReleaseBuilds = false; abortOnError = false }

    signingConfigs {
        getByName("debug") {
            storeFile = file("keystore.jks")
            storePassword = "ubydstore"
            keyAlias = "ubyd"
            keyPassword = "ubydstore"
        }
    }

    defaultConfig {
        applicationId = "com.euler.catalog"
        minSdk = 24
        // targetSdk 25 (v78): igual ao Electro e ao Overdrive — o firmware BYD só entrega as permissões
        // internas (ACC, bateria, ar) para apps nesse modo. Teste no Dolphin GS.
        targetSdk = 25
        versionCode = 174
        versionName = "14.41"

        // Multimídias dos carros são arm64 — limita os .so nativos (sherpa-onnx) a essa ABI.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        // WebRTC (câmeras ao vivo) traz bibliotecas nativas: só ARM (as multimídias são ARM), APK menor.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }

        // v172: Whisper (whisper.cpp) compilado só para arm64 (as multimídias são arm64). Em ABI sem
        // a biblioteca o assistente segue no Vosk.
        externalNativeBuild {
            cmake {
                abiFilters("arm64-v8a")
                arguments("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_static")
                cppFlags("-std=c++17")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // v172: falas prontas da voz Razo (WAV) e modelo: não comprimir dentro do APK
    androidResources { noCompress += listOf("wav") }

    buildTypes {
        getByName("debug") {
            // Ofuscacao (R8): embaralha com.euler.catalog, preserva dadb/okio/WorkManager (ver
            // proguard-rules.pro). A CI gera assembleDebug com esta keystore, entao o APK de
            // producao tambem fica ofuscado. proguard-android.txt = ofuscar/encolher SEM otimizacao
            // agressiva (mais seguro p/ ADB/reflexao).
            // IMPORTANTE: o AGP novo NAO ofusca build 'debuggable'. Entao tiramos a flag de debug
            // (continua assinado com a mesma keystore -> os carros aceitam a atualizacao). Em producao
            // nem faz sentido ser debuggable.
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("release") {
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
}

dependencies {
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    // Cliente ADB: shell no próprio carro via 127.0.0.1:5555 (Device Owner sem notebook, cluster).
    implementation("dev.mobile:dadb:1.2.10")
    // Voz offline (Vosk/Kaldi): motor nativo feito pra hardware fraco/antigo (roda onde o
    // onnxruntime do sherpa crashava ao criar sessao). O modelo pt-BR (vosk-model-small-pt-0.3)
    // e baixado pelo CI e embutido em assets/model-pt, entao funciona offline ja na 1a vez.
    implementation("com.alphacephei:vosk-android:0.3.47")
    // Câmeras ao vivo (v60): WebRTC pré-compilado + WebSocket pro hub de sinalização.
    implementation("io.github.webrtc-sdk:android:114.5735.10")   // WebRTC puro (Java), sem dependência de Kotlin novo
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Libera chamadas internas do Android (lista branca do ACC e permissões da BYD, como o Overdrive faz).
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
}
