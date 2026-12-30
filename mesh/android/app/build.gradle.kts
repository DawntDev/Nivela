plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.dawnt.nivela.mesh"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.dawnt.nivela.mesh"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.2.2"
    }

    // La clave de las versiones publicadas llega por variables de entorno (secretos de GitHub). Sin ella se firma con la
    // de depuración, que cambia en cada equipo: vale para probar, pero Android no la acepta como actualización.
    val releaseKey = System.getenv("MESH_KEYSTORE_FILE")?.let { path ->
        signingConfigs.create("release") {
            storeFile = file(path)
            storePassword = System.getenv("MESH_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("MESH_KEY_ALIAS")
            keyPassword = System.getenv("MESH_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = releaseKey ?: signingConfigs.getByName("debug")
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
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
