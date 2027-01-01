pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Only for `security-takya`. GitHub Packages asks for a token even for what is public: `gpr.user` and
        // `gpr.key` in ~/.gradle/gradle.properties, or GITHUB_ACTOR and GITHUB_TOKEN.
        maven {
            name = "Takya"
            url = uri("https://maven.pkg.github.com/nubitio/takya")
            credentials {
                username = providers.gradleProperty("gpr.user").orElse(providers.environmentVariable("GITHUB_ACTOR")).orNull
                password = providers.gradleProperty("gpr.key").orElse(providers.environmentVariable("GITHUB_TOKEN")).orNull
            }
            content { includeGroup("io.nubit.takya") }
        }
    }
}

rootProject.name = "nubit-mobile"
include(":core", ":session", ":telemetry", ":telemetry-otlp", ":telemetry-posthog", ":network", ":config", ":links", ":push", ":security", ":security-takya", ":outbox", ":testing", ":bom")
