import net.ltgt.gradle.errorprone.errorprone

// Apply to every project that compiles Java. Error Prone runs inside javac, so
// check compiles every source set, including ones no test depends on.
plugins {
    java
    id("net.ltgt.errorprone")
}

val libs = versionCatalogs.named("libs")

dependencies { "errorprone"(libs.findLibrary("error-prone-core").get()) }

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Werror"))
    options.errorprone.disableWarningsInGeneratedCode = true
}

tasks.check { dependsOn(sourceSets.map { it.classesTaskName }) }
