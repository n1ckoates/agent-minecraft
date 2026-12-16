// The Fabric mod that runs inside each live client.
plugins { id("agent-minecraft.error-prone") }

group = "com.nickoates.agentminecraft"

version = rootProject.version

repositories { mavenCentral() }

java.toolchain.languageVersion = JavaLanguageVersion.of(rootProject.extra["jdk"] as Int)

// The installer's ordered classpath, Fabric Loader included. Nothing else joins it.
val game = rootProject.extra["modGame"] as FileCollection
@Suppress("UNCHECKED_CAST") val release = rootProject.extra["release"] as Map<String, Any>
val pinsFile = rootProject.file("package.json")

dependencies {
    // Minecraft supplies Gson at runtime. Tests run without the game.
    testImplementation("com.google.code.gson:gson:2.13.2")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

sourceSets.main { compileClasspath += game }

tasks.compileJava {
    inputs.file(pinsFile)
    dependsOn(":runtimeFiles")
    options.compilerArgs.add("-proc:none")
}

tasks.processResources {
    inputs.file(pinsFile)
    inputs.properties(release)
    filesMatching(listOf("fabric.mod.json", "agent-minecraft.mixins.json")) { expand(release) }
}

tasks.test { useJUnitPlatform() }

tasks.jar { archiveFileName.set("agent-minecraft-mod.jar") }
