// Minecraft save readers, registry defaults, codecs and GPU effects for the Go CLI.
plugins { id("agent-minecraft.error-prone") }

group = "com.nickoates.agentminecraft.preview"

version = rootProject.version

repositories { mavenCentral() }

java.toolchain.languageVersion = JavaLanguageVersion.of(rootProject.extra["jdk"] as Int)

val game = rootProject.extra["previewGame"] as FileCollection

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

sourceSets.main { compileClasspath += game }

sourceSets.test {
    compileClasspath += game
    runtimeClasspath += game
}

tasks.compileJava {
    dependsOn(":previewFiles")
    options.compilerArgs.add("-proc:none")
}

tasks.test { useJUnitPlatform() }

tasks.jar {
    archiveFileName.set("preview.jar")
    manifest { attributes("Implementation-Version" to project.version) }
}

// Bake this once so individual previews don't need to bootstrap the game registries.
val defaultsDir = layout.buildDirectory.dir("generated/blockDefaults")
val defaultsFile = defaultsDir.map { it.file("defaults.properties") }
val blockDefaults =
    tasks.register<JavaExec>("blockDefaults") {
        dependsOn(tasks.classes)
        classpath = sourceSets.main.get().output + game
        mainClass.set("com.nickoates.agentminecraft.preview.BlockDefaults")
        // Registry extraction needs no native memory access. Keep JOML off sun.misc.Unsafe.
        systemProperty("joml.nounsafe", "true")
        systemProperty("log4j2.configurationFile", "classpath:agent-minecraft-preview-logging.xml")
        args(defaultsFile.get().asFile.absolutePath)
        inputs.file(rootProject.file("package.json"))
        outputs.file(defaultsFile)
    }

tasks.jar {
    dependsOn(blockDefaults)
    from(defaultsDir)
}

tasks.test {
    dependsOn(blockDefaults)
    classpath += files(defaultsDir)
}

val smoke =
    sourceSets.create("smoke") {
        compileClasspath += sourceSets.main.get().output + game
        runtimeClasspath += sourceSets.main.get().output + game + files(defaultsDir)
    }

tasks.named<JavaCompile>(smoke.compileJavaTaskName) { options.compilerArgs.add("-proc:none") }

tasks.register<JavaExec>("smokeTest") {
    group = "verification"
    description = "Render offline fixtures and check both graphics backends."
    dependsOn(":installDist")
    classpath = smoke.runtimeClasspath
    mainClass.set("com.nickoates.agentminecraft.preview.SmokeTest")
    // Drive the binary installDist just built, as a user would.
    systemProperty(
        "agentminecraft.cli",
        rootProject.layout.buildDirectory
            .file("install/agent-minecraft/bin/agent-minecraft")
            .get()
            .asFile,
    )
    systemProperty("java.awt.headless", "true")
    systemProperty("log4j2.configurationFile", "classpath:agent-minecraft-preview-logging.xml")
}
