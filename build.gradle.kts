plugins { application }

group = "dev.agentmc"
version = "0.1.0"

repositories { mavenCentral() }
java.toolchain.languageVersion = JavaLanguageVersion.of(25)
application { mainClass.set("dev.agentmc.Main") }

dependencies {
    implementation("com.google.code.gson:gson:2.13.2")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform() }

// Compile against the same official JARs as the local game, without bundling them.
sourceSets.main { java.srcDir("src/shared/java") }
val mod by sourceSets.creating {
    java.srcDir("src/shared/java")
    compileClasspath += files(".runtime/client.jar") +
        fileTree(".runtime/libraries") { include("**/*.jar") } +
        fileTree(".runtime/fabric") { include("**/*.jar") }
}
val runtimeFiles = tasks.register<JavaExec>("runtimeFiles") {
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.agentmc.Main")
    args("install")
    systemProperty("agent.root", projectDir.absolutePath)
}
tasks.named<JavaCompile>(mod.compileJavaTaskName) {
    dependsOn(runtimeFiles)
    options.compilerArgs.add("-proc:none")
}
val modJar = tasks.register<Jar>("modJar") {
    from(mod.output)
    archiveFileName.set("agent-minecraft-mod.jar")
}
tasks.assemble { dependsOn(modJar) }
tasks.installDist { from(modJar) { into("mod") } }
