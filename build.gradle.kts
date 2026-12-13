plugins { java }
group = "dev.mcpreview"
version = "0.1.0"
repositories { mavenCentral() }
java.toolchain.languageVersion = JavaLanguageVersion.of(25)

val setup = sourceSets.create("setup")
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

// Bake this once so individual previews don't need to bootstrap the game registries.
val defaultsDir = layout.buildDirectory.dir("generated/blockDefaults")
val defaultsFile = defaultsDir.map { it.file("defaults.properties") }
val blockDefaults = tasks.register<JavaExec>("blockDefaults") {
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().output + game
    mainClass.set("dev.mcpreview.BlockDefaults")
    systemProperty("log4j2.configurationFile", "classpath:mcpreview-logging.xml")
    args(defaultsFile.get().asFile.absolutePath)
    outputs.file(defaultsFile)
}
tasks.jar { dependsOn(blockDefaults); from(defaultsDir) }
tasks.test {
    dependsOn(blockDefaults)
    classpath += files(defaultsDir)
}
