plugins { java }

group = "dev.agentmc"
version = "0.2.0"
repositories { mavenCentral() }
java.toolchain.languageVersion = JavaLanguageVersion.of(25)

val binary = layout.buildDirectory.file("native/agent-minecraft")
val goBuild = tasks.register<Exec>("goBuild") {
    workingDir("cli")
    inputs.files(fileTree("cli") { include("*.go","go.mod"); exclude("*_test.go") })
    outputs.file(binary)
    commandLine("go", "build", "-trimpath", "-o", binary.get().asFile, ".")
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
val mod = sourceSets.create("mod") {
    compileClasspath += sourceSets.main.get().output + files(".runtime/client.jar") +
        fileTree(".runtime/libraries") { include("**/*.jar") } +
        fileTree(".runtime/fabric") { include("**/*.jar") }
}
val runtimeFiles = tasks.register<Exec>("runtimeFiles") {
    dependsOn(goBuild)
    environment("AGENT_MINECRAFT_ROOT", projectDir.absolutePath)
    commandLine(binary.get().asFile, "install")
}
tasks.named<JavaCompile>(mod.compileJavaTaskName) {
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
    from(modJar) { into("mod") }
    from(binary) { into("bin"); filePermissions { unix("755") } }
}
