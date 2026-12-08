plugins {
    id("com.android.application")
}

android {
    namespace = "build.amphora.plugin.itch"
    compileSdk = 37

    defaultConfig {
        applicationId = "build.amphora.plugin.itch"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        localeFilters += setOf("en", "zh-rCN")
    }

    val releaseKsPath = System.getenv("ITCH_PLUGIN_KEYSTORE_PATH")
    val releaseKsPass = System.getenv("ITCH_PLUGIN_KEYSTORE_PASSWORD")
    val releaseKeyAlias = System.getenv("ITCH_PLUGIN_KEY_ALIAS")
    val releaseKeyPass = System.getenv("ITCH_PLUGIN_KEY_PASSWORD")
    val hasReleaseSigning =
        !releaseKsPath.isNullOrBlank() &&
            file(releaseKsPath).isFile &&
            !releaseKsPass.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPass.isNullOrBlank()
    val requireReleaseSigning =
        providers.gradleProperty("amphora.requireReleaseSigning").orNull == "true"
    if (requireReleaseSigning && !hasReleaseSigning) {
        error(
            "amphora.requireReleaseSigning=true requires ITCH_PLUGIN_KEYSTORE_PATH (existing file), " +
                "ITCH_PLUGIN_KEYSTORE_PASSWORD, ITCH_PLUGIN_KEY_ALIAS, and ITCH_PLUGIN_KEY_PASSWORD.",
        )
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKsPath!!)
                storePassword = releaseKsPass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
        ignoreTestSources = true
        disable += setOf("NewerVersionAvailable", "GradleDependency", "AndroidGradlePluginVersion")
    }
}

val amphoraPluginApiVersion = providers.gradleProperty("amphora.pluginApiVersion").getOrElse("0.2.0")

dependencies {
    implementation("build.amphora:amphora-plugin-api:$amphoraPluginApiVersion")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
