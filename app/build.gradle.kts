plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// JGit owns and caches the Inflater used by WindowCursor. Android's
// InflaterInputStream.close() ends externally supplied inflaters, unlike the
// JDK behavior JGit expects. Replace the affected JGit stream factories while
// retaining JGit's normal transitive dependency graph.
val jgitRuntimeClasspath by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    // Keep JGit's SLF4J API aligned with the 2.x API already used by slf4j-nop.
    resolutionStrategy.force("org.slf4j:slf4j-api:2.0.16")
}

val androidCompatibleJgitJar by tasks.registering(Jar::class) {
    archiveFileName.set("org.eclipse.jgit-6.10.1-android.jar")
    destinationDirectory.set(layout.buildDirectory.dir("patched-jgit"))
    from({
        zipTree(jgitRuntimeClasspath.files.single {
            it.name == "org.eclipse.jgit-6.10.1.202505221210-r.jar"
        })
    }) {
        exclude(
            "org/eclipse/jgit/internal/storage/file/UnpackedObject.class",
            "org/eclipse/jgit/internal/storage/file/UnpackedObject$*.class",
            "org/eclipse/jgit/internal/storage/file/LargePackedWholeObject.class"
        )
    }
}

android {
    namespace = "me.rain.git"
    compileSdk = 35

    defaultConfig {
        applicationId = "me.rain.git"
        minSdk = 30
        targetSdk = 35
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 42
        versionName = "1.3.6"
    }

    signingConfigs {
        val signingPath = System.getenv("RAINGIT_SIGNING_STORE_FILE")
        if (!signingPath.isNullOrBlank()) {
            create("ciRelease") {
                storeFile = file(signingPath)
                storePassword = System.getenv("RAINGIT_SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("RAINGIT_SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("RAINGIT_SIGNING_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("ciRelease")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources.excludes += setOf("META-INF/DEPENDENCIES")
        resources.merges += setOf("META-INF/NOTICE*", "META-INF/LICENSE*")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.08.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    jgitRuntimeClasspath("org.eclipse.jgit:org.eclipse.jgit:6.10.1.202505221210-r")
    implementation(files(androidCompatibleJgitJar))
    implementation(files(jgitRuntimeClasspath.filter {
        it.name != "org.eclipse.jgit-6.10.1.202505221210-r.jar" &&
            it.name != "slf4j-api-2.0.16.jar"
    }))
    implementation("org.slf4j:slf4j-nop:2.0.16")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
