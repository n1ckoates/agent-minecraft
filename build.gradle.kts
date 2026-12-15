import java.util.Properties

plugins { java }

group = "dev.agentmc"
version = "0.2.0"
repositories { mavenCentral() }
val pinsFile = file("minecraft.properties")
val pins = Properties().apply { pinsFile.inputStream().use { load(it) } }
val toolVersion = version.toString()
val jdk = pins.getProperty("java.version").toInt()
java.toolchain.languageVersion = JavaLanguageVersion.of(jdk)

val binary = layout.buildDirectory.file("native/agent-minecraft")
val goBuild = tasks.register<Exec>("goBuild") {
    workingDir("cli")
    inputs.files(fileTree("cli") { include("*.go","go.mod"); exclude("*_test.go") })
    outputs.file(binary)
    inputs.file(pinsFile)
    inputs.property("toolVersion", toolVersion)
    commandLine("go", "build", "-trimpath", "-ldflags", "-X main.toolVersion=$toolVersion", "-o", binary.get().asFile, ".")
}
val goTest = tasks.register<Exec>("goTest") {
    workingDir("cli")
    commandLine("go", "test", "./...")
}
dependencies {
    implementation("com.google.code.gson:gson:2.13.2")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform(); dependsOn(goTest) }
tasks.jar { enabled = false }

// Only the mod needs Minecraft on its compile classpath.
sourceSets.main { java.srcDir("src/shared/java") }
val classpathFile = layout.buildDirectory.file("minecraft-classpath.txt")
val runtimeFiles = tasks.register<Exec>("runtimeFiles") {
    dependsOn(goBuild)
    inputs.file(pinsFile)
    environment("AGENT_MINECRAFT_ROOT", projectDir.absolutePath)
    environment("AGENT_BUILD_CLASSPATH", classpathFile.get().asFile.absolutePath)
    commandLine(binary.get().asFile, "install")
}
val game = files(runtimeFiles.map {
    classpathFile.get().asFile.readText().split(File.pathSeparatorChar).map(::File)
})
val mod = sourceSets.create("mod") {
    compileClasspath += sourceSets.main.get().output + game
}
tasks.named<ProcessResources>(mod.processResourcesTaskName) {
    inputs.file(pinsFile)
    inputs.property("toolVersion", toolVersion)
    filesMatching(listOf("fabric.mod.json","agent-minecraft.mixins.json")) {
        expand("minecraft" to pins.getProperty("minecraft.version"),
               "loader" to pins.getProperty("fabric.loader.version"), "jdk" to jdk,
               "toolVersion" to toolVersion)
    }
}
tasks.named<JavaCompile>(mod.compileJavaTaskName) {
    inputs.file(pinsFile)
    dependsOn(runtimeFiles)
    options.compilerArgs.add("-proc:none")
}
val modJar = tasks.register<Jar>("modJar") {
    from(mod.output, sourceSets.main.get().output)
    archiveFileName.set("agent-minecraft-mod.jar")
}
tasks.assemble { dependsOn(modJar, goBuild) }
tasks.register<Sync>("installDist") {
    dependsOn(goBuild)
    into(layout.buildDirectory.dir("install/agent-minecraft"))
    from(pinsFile)
    from(modJar) { into("mod") }
    from(binary) { into("bin"); filePermissions { unix("755") } }
}

tasks.register<Exec>("smokeTest") {
    group = "verification"
    description = "Manually exercise a hidden client. Add -Pserver=127.0.0.1:PORT for multiplayer checks."
    dependsOn("installDist")
    workingDir("cli")
    commandLine("go", "run", "./smoke")
    providers.gradleProperty("server").orNull?.let { args("--server", it) }
}

apply(from = "gradle/update-minecraft.gradle.kts")
