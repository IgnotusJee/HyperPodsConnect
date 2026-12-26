// Top-level build file where you can add configuration options common to all sub-projects/modules.
buildscript {
    dependencies {
        // Upgrade KGP from AGP 9's default (2.2.10) to 2.3.20
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
    }
}

plugins {
    alias(libs.plugins.agp.app) apply false
    alias(libs.plugins.agp.lib) apply false
}

tasks.register<Delete>("clean") {
    delete(layout.buildDirectory)
}

// Check the resolved production graphs, including dependencies introduced transitively.
configure(listOf(project(":core"), project(":transport:android"))) {
    val sharedModule = path
    val allowedProjects = if (sharedModule == ":core") setOf(":core") else setOf(sharedModule, ":core")
    val productionClasspaths = listOf("compileClasspath", "runtimeClasspath",
        "debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")
    configurations.matching { it.name in productionClasspaths }.configureEach {
        incoming.afterResolve {
            val forbidden = resolutionResult.allComponents.map { it.id }.filter { id ->
                when (id) {
                    is ProjectComponentIdentifier -> id.projectPath !in allowedProjects
                    is ModuleComponentIdentifier -> id.group !in setOf(
                        "org.jetbrains.kotlin", "org.jetbrains.kotlinx", "org.jetbrains",
                    )
                    else -> true
                }
            }
            check(forbidden.isEmpty()) { "$sharedModule has non-portable dependencies on $path: $forbidden" }
        }
    }
}
