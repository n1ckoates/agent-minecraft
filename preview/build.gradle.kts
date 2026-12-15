import java.util.Properties

plugins { java }
group = "dev.mcpreview"
version = "0.1.0"
repositories { mavenCentral() }

val pinsFile = file("minecraft.properties")
val pins = Properties().apply { pinsFile.inputStream().use { load(it) } }
java.toolchain.languageVersion = JavaLanguageVersion.of(pins.getProperty("java.version").toInt())

val setup = sourceSets.create("setup")
dependencies {
    add(setup.implementationConfigurationName, "com.google.code.gson:gson:2.13.2")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val classpathFile = layout.buildDirectory.file("minecraft-classpath.txt")
val runtimeFiles = tasks.register<JavaExec>("runtimeFiles") {
    classpath = setup.runtimeClasspath
    mainClass.set("dev.mcpreview.RuntimeFiles")
    inputs.file(pinsFile)
    args(projectDir.resolve(".runtime"), pinsFile, classpathFile.get().asFile)
}
// Resolve only after setup. Cached JARs from earlier releases are never on this path.
val game = files(runtimeFiles.map {
    classpathFile.get().asFile.readText().split(File.pathSeparatorChar).map(::File)
})
sourceSets.main { compileClasspath += game }
sourceSets.test {
    compileClasspath += game + setup.output
    runtimeClasspath += game + setup.output
}
tasks.compileJava {
    dependsOn(runtimeFiles)
    inputs.file(pinsFile)
    options.compilerArgs.add("-proc:none")
}
tasks.processResources { from(pinsFile) }
tasks.test { useJUnitPlatform() }
tasks.jar {
    archiveFileName.set("mcpreview.jar")
    manifest { attributes("Implementation-Version" to project.version) }
}
tasks.register<Copy>("installDist") {
    dependsOn(tasks.jar)
    from(pinsFile)
    into(layout.buildDirectory.dir("install"))
}

// Bake this once so individual previews don't need to bootstrap the game registries.
val defaultsDir = layout.buildDirectory.dir("generated/blockDefaults")
val defaultsFile = defaultsDir.map { it.file("defaults.properties") }
val blockDefaults = tasks.register<JavaExec>("blockDefaults") {
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().output + game
    mainClass.set("dev.mcpreview.BlockDefaults")
    systemProperty("log4j2.configurationFile", "classpath:mcpreview-logging.xml")
    args(defaultsFile.get().asFile.absolutePath)
    inputs.file(pinsFile)
    outputs.file(defaultsFile)
}
tasks.jar { dependsOn(blockDefaults); from(defaultsDir) }
tasks.test {
    dependsOn(blockDefaults)
    classpath += files(defaultsDir)
}

val smoke = sourceSets.create("smoke") {
    compileClasspath += sourceSets.main.get().output + game
    runtimeClasspath += sourceSets.main.get().output + game + files(defaultsDir)
}
tasks.named<JavaCompile>(smoke.compileJavaTaskName) { options.compilerArgs.add("-proc:none") }
tasks.register<JavaExec>("smokeTest") {
    group = "verification"
    description = "Render offline fixtures and check both graphics backends."
    dependsOn("installDist")
    classpath = smoke.runtimeClasspath
    mainClass.set("dev.mcpreview.SmokeTest")
    systemProperty("java.awt.headless", "true")
    systemProperty("log4j2.configurationFile", "classpath:mcpreview-logging.xml")
}

apply(from = "gradle/update-minecraft.gradle.kts")
