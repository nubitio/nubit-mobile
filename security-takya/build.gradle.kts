import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

// Android only: Takya protects Android apps. On iOS an app cannot look at the phone; see `security`.
kotlin {
    explicitApi()

    android {
        namespace = "io.nubit.mobile.security.takya"
        compileSdk {
            version = release(37) { minorApiLevel = 1 }
        }
        minSdk = 25
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        withHostTest {}
    }

    sourceSets {
        androidMain.dependencies {
            api(project(":security"))
            api(libs.takya.runtime)
        }
        getByName("androidHostTest").dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}
