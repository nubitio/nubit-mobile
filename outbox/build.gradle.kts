import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    explicitApi()

    android {
        namespace = "io.nubit.mobile.outbox"
        compileSdk {
            version = release(37) { minorApiLevel = 1 }
        }
        minSdk = 25
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        withHostTest {}
    }

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(libs.coroutines.core)
            // Only the interfaces: each app brings the driver it already has.
            api(libs.sqlite)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
            implementation(libs.sqlite.bundled)
        }
    }
}

// The tests run on the computer: the driver for Android brings SQLite only for phones.
configurations.matching { it.name == "androidHostTestRuntimeClasspath" }.configureEach {
    resolutionStrategy.dependencySubstitution {
        val version = libs.versions.sqlite.get()
        substitute(module("androidx.sqlite:sqlite-bundled")).using(module("androidx.sqlite:sqlite-bundled-jvm:$version"))
        substitute(module("androidx.sqlite:sqlite-bundled-android"))
            .using(module("androidx.sqlite:sqlite-bundled-jvm:$version"))
    }
}
