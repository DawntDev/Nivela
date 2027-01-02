plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Lo común con las computadoras, en Rust. Lo compila core/scripts/build-mesh-android.sh y no se guarda en git
val core = rootProject.layout.buildDirectory.get().dir("core")

android {
    namespace = "dev.dawnt.nivela.mesh"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.dawnt.nivela.mesh"
        minSdk = 26
        targetSdk = 35
        versionCode = 7
        versionName = "0.2.6"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    sourceSets["main"].apply {
        jniLibs.srcDir(core.dir("jniLibs"))
        kotlin.srcDir(core.dir("kotlin"))
    }
    testOptions.unitTests.all { it.systemProperty("jna.library.path", core.dir("host").asFile.path) }

    // La clave de las versiones publicadas es la de la app y llega por variables de entorno (secretos de GitHub). Sin ella se firma con la
    // de depuración, que cambia en cada equipo: vale para probar, pero Android no la acepta como actualización.
    val releaseKey = System.getenv("NIVELA_KEYSTORE_FILE")?.let { path ->
        signingConfigs.create("release") {
            storeFile = file(path)
            storePassword = System.getenv("NIVELA_KEYSTORE_PASSWORD")
            keyAlias = "nivela"
            keyPassword = System.getenv("NIVELA_KEYSTORE_PASSWORD")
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

val checkCore by tasks.registering {
    val bindings = core.file("kotlin/uniffi/nivela_core/nivela_core.kt").asFile
    doLast { check(bindings.exists()) { "Falta la parte en Rust. Ejecuta antes: bash core/scripts/build-mesh-android.sh" } }
}
tasks.named("preBuild") { dependsOn(checkCore) }

dependencies {
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    testImplementation("net.java.dev.jna:jna:5.17.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
