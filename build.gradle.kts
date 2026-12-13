plugins { java }
group = "dev.mcpreview"
version = "0.1.0"
repositories { mavenCentral() }
java.toolchain.languageVersion = JavaLanguageVersion.of(25)

val setup by sourceSets.creating
val game = files(".runtime/client.jar") + fileTree(".runtime/libraries") { include("*.jar") }
sourceSets.main { compileClasspath += game }
sourceSets.test {
    compileClasspath += game
    runtimeClasspath += game
}
dependencies {
    add(setup.implementationConfigurationName, "com.google.code.gson:gson:2.13.2")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
val runtimeFiles = tasks.register<JavaExec>("runtimeFiles") {
    classpath = setup.runtimeClasspath
    mainClass.set("dev.mcpreview.RuntimeFiles")
    args(projectDir.resolve(".runtime").absolutePath)
}
tasks.compileJava {
    dependsOn(runtimeFiles)
    options.compilerArgs.add("-proc:none")
}
tasks.test { useJUnitPlatform() }
tasks.jar { archiveFileName.set("mcpreview.jar") }
tasks.register("installDist") { dependsOn(tasks.jar) }
