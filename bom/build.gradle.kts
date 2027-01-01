// One version for every module: an app names the BOM's and none of the others.
plugins {
    `java-platform`
}

dependencies {
    constraints {
        rootProject.subprojects.filter { it != project }.forEach { api(project(it.path)) }
    }
}

publishing {
    publications {
        create<MavenPublication>("bom") {
            from(components["javaPlatform"])
        }
    }
}
