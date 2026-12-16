import groovy.json.JsonSlurper

// Orchestrates the Go CLI and the Java projects in java/. Pins come from package.json.
plugins {
    base
    id("agent-minecraft.quality")
}

repositories { mavenCentral() }

group = "com.nickoates.agentminecraft"

val pinsFile = file("package.json")
val pkg = JsonSlurper().parse(pinsFile) as Map<*, *>
val pins = pkg["minecraft"] as Map<*, *>
val loader = pins["fabricLoader"] as Map<*, *>

version = pkg["version"] as String

// Read by java/mod and java/preview.
extra["jdk"] = pins["java"] as Int

extra["release"] =
    mapOf(
        "toolVersion" to version.toString(),
        "minecraft" to pins["version"]!!,
        "loader" to loader["version"]!!,
        "jdk" to pins["java"]!!,
    )

// Recursive Go inputs. Tests and the smoke command are not part of the CLI binary.
val cli = file("cli")
val goSources =
    fileTree(cli) {
        include("**/*.go", "go.mod", "go.sum")
        exclude("**/*_test.go", "cmd/smoke/**")
    }

// Compile the resolver without the JARs it helps build.
val bootstrap = layout.buildDirectory.file("native/bootstrap")
val goBootstrap =
    tasks.register<Exec>("goBootstrap") {
        workingDir(cli)
        inputs.files(
            goSources.matching {
                include(
                    "cmd/bootstrap/**",
                    "internal/minecraft/**",
                    "internal/version/**",
                    "go.mod",
                    "go.sum",
                )
            }
        )
        inputs.property("host", System.getProperty("os.name") + System.getProperty("os.arch"))
        outputs.file(bootstrap)
        commandLine("go", "build", "-trimpath", "-o", bootstrap.get().asFile, "./cmd/bootstrap")
    }
val goTest =
    tasks.register<Exec>("goTest") {
        workingDir(cli)
        commandLine("go", "test", "./...")
    }

tasks.register("test") {
    group = "verification"
    description = "Runs the Go tests. The Java projects add their own test tasks."
    dependsOn(goTest)
}

tasks.check { dependsOn("test") }

// Each Java project compiles against exactly the installer's ordered classpath.
fun resolveGame(name: String, preview: Boolean): FileCollection {
    val output = layout.buildDirectory.file("$name-classpath.txt")
    val resolve =
        tasks.register<Exec>(name) {
            dependsOn(goBootstrap)
            inputs.file(pinsFile)
            workingDir(cli)
            commandLine(
                bootstrap.get().asFile,
                if (preview) "vanilla" else "mod",
                output.get().asFile,
            )
        }
    return files(
        resolve.map {
            output.get().asFile.readText().split(File.pathSeparatorChar).map(::File)
        }
    )
}

extra["modGame"] = resolveGame("runtimeFiles", false)

extra["previewGame"] = resolveGame("previewFiles", true)

// Native and cross builds embed these generated, ignored files beside the tracked
// Go sources. Minecraft itself is never bundled.
val bundleDir = file("cli/internal/bundle")
val bundled =
    mapOf(
            "package.json" to pinsFile,
            "agent-minecraft-mod.jar" to
                project(":mod")
                    .layout
                    .buildDirectory
                    .file("libs/agent-minecraft-mod.jar")
                    .get()
                    .asFile,
            "preview.jar" to
                project(":preview").layout.buildDirectory.file("libs/preview.jar").get().asFile,
        )
        .mapKeys { bundleDir.resolve(it.key) }
val bundle =
    tasks.register("bundle") {
        description = "Writes the pins and Java components for the embedded Go build."
        dependsOn(":mod:jar", ":preview:jar")
        inputs.files(bundled.values)
        outputs.files(bundled.keys)
        doLast { bundled.forEach { (target, source) -> source.copyTo(target, overwrite = true) } }
    }

tasks.clean { delete(bundled.keys) }

val binary = layout.buildDirectory.file("native/agent-minecraft")
val goBuild =
    tasks.register<Exec>("goBuild") {
        dependsOn(bundle)
        inputs.files(goSources)
        inputs.files(bundled.keys)
        inputs.property("host", System.getProperty("os.name") + System.getProperty("os.arch"))
        workingDir(cli)
        outputs.file(binary)
        environment("CGO_ENABLED", "0")
        commandLine(
            "go",
            "build",
            "-buildvcs=false",
            "-tags",
            "embedded",
            "-trimpath",
            "-ldflags=-s -w",
            "-o",
            binary.get().asFile,
            "./cmd/agent-minecraft",
        )
    }

tasks.assemble { dependsOn(goBuild) }

tasks.register<Sync>("installDist") {
    dependsOn(goBuild)
    into(layout.buildDirectory.dir("install/agent-minecraft"))
    from(binary) {
        into("bin")
        filePermissions { unix("755") }
    }
}

tasks.register<Exec>("smokeTest") {
    group = "verification"
    description =
        "Manually exercise a hidden client. Add -Pserver=127.0.0.1:PORT for multiplayer checks."
    dependsOn("installDist")
    workingDir(cli)
    commandLine("go", "run", "./cmd/smoke")
    providers.gradleProperty("server").orNull?.let { args("--server", it) }
}

apply(from = "gradle/update-minecraft.gradle.kts")
