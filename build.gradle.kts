import groovy.json.JsonSlurper

plugins { java }

group = "com.nickoates.agentminecraft"
repositories { mavenCentral() }
val pinsFile = file("package.json")
val pkg = JsonSlurper().parse(pinsFile) as Map<*, *>
val pins = pkg["minecraft"] as Map<*, *>
val loader = pins["fabricLoader"] as Map<*, *>
version = pkg["version"] as String
val toolVersion = version.toString()
val jdk = pins["java"] as Int
java.toolchain.languageVersion = JavaLanguageVersion.of(jdk)

// Compile the resolver without the two JARs it helps build.
val bootstrap = layout.buildDirectory.file("native/bootstrap")
val goSources = fileTree("cli") { include("*.go", "go.mod"); exclude("*_test.go") }
val goBootstrap = tasks.register<Exec>("goBootstrap") {
    workingDir("cli")
    inputs.files(goSources)
    inputs.property("host", System.getProperty("os.name") + System.getProperty("os.arch"))
    outputs.file(bootstrap)
    commandLine("go", "build", "-trimpath", "-o", bootstrap.get().asFile, ".")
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
fun resolveGame(name: String, preview: Boolean): FileCollection {
    val output = layout.buildDirectory.file("$name-classpath.txt")
    val resolve = tasks.register<Exec>(name) {
        dependsOn(goBootstrap)
        inputs.file(pinsFile)
        workingDir("cli")
        commandLine(bootstrap.get().asFile, if (preview) "vanilla" else "mod", output.get().asFile)
    }
    return files(resolve.map {
        output.get().asFile.readText().split(File.pathSeparatorChar).map(::File)
    })
}
val game = resolveGame("runtimeFiles", false)
extra["previewGame"] = resolveGame("previewFiles", true)
val mod = sourceSets.create("mod") {
    compileClasspath += sourceSets.main.get().output + game
}
tasks.named<ProcessResources>(mod.processResourcesTaskName) {
    inputs.file(pinsFile)
    inputs.property("toolVersion", toolVersion)
    filesMatching(listOf("fabric.mod.json","agent-minecraft.mixins.json")) {
        expand("minecraft" to pins["version"]!!,
               "loader" to loader["version"]!!, "jdk" to jdk,
               "toolVersion" to toolVersion)
    }
}
tasks.named<JavaCompile>(mod.compileJavaTaskName) {
    inputs.file(pinsFile)
    dependsOn("runtimeFiles")
    options.compilerArgs.add("-proc:none")
}
val modJar = tasks.register<Jar>("modJar") {
    from(mod.output, sourceSets.main.get().output)
    archiveFileName.set("agent-minecraft-mod.jar")
}
// Native and cross builds share these exact inputs. Minecraft itself is never bundled.
val staged = layout.buildDirectory.dir("cli")
val stageCLI = tasks.register<Sync>("stageCLI") {
    dependsOn(":preview:jar")
    into(staged)
    from(goSources)
    from(pinsFile)
    from(modJar)
    from(project(":preview").layout.buildDirectory.file("libs/preview.jar"))
}
val binary = layout.buildDirectory.file("native/agent-minecraft")
val goBuild = tasks.register<Exec>("goBuild") {
    dependsOn(stageCLI)
    inputs.dir(staged)
    workingDir(staged)
    outputs.file(binary)
    environment("CGO_ENABLED", "0")
    commandLine("go", "build", "-buildvcs=false", "-tags", "embedded", "-trimpath", "-ldflags=-s -w", "-o", binary.get().asFile, ".")
}
tasks.assemble { dependsOn(goBuild) }
tasks.register<Sync>("installDist") {
    dependsOn(goBuild)
    into(layout.buildDirectory.dir("install/agent-minecraft"))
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
