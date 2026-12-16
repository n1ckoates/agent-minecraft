import agentminecraft.GoFormat
import agentminecraft.GoVet
import agentminecraft.Staticcheck

// Repository-wide formatting and linting. Apply to the root project only.
// `./gradlew format` rewrites files. `./gradlew check` only reports.
plugins { id("com.diffplug.spotless") }

// Repository layout. Keep path assumptions here.
val goModule = layout.projectDirectory.dir("cli")
val goEmbedTags = listOf("embedded")
val goTargets = listOf("linux", "darwin")
val tools = layout.projectDirectory.dir("tools")
val jsDirs = listOf("bin", "scripts", "web")
// The oxc configs and the module that resolves their Ultracite presets.
val jsConfigs = listOf("oxfmt.config.mts", "oxlint.config.mts", "tools/ultracite.mts")
val jsSources = jsDirs.map { "$it/**/*.{ts,tsx,mts,cts,js,cjs,mjs}" } + jsConfigs

val libs = versionCatalogs.named("libs")
val untracked = listOf("**/build/**", "**/.*/**", "**/node_modules/**")

spotless {
    java {
        target(
            fileTree(".") {
                include("**/*.java")
                exclude(untracked)
            }
        )
        googleJavaFormat(libs.findVersion("google-java-format").get().requiredVersion).aosp()
    }
    kotlin {
        target(
            fileTree(".") {
                include("**/*.kt")
                exclude(untracked)
            }
        )
        ktfmt(libs.findVersion("ktfmt").get().requiredVersion).kotlinlangStyle()
    }
    kotlinGradle {
        target(
            fileTree(".") {
                include("**/*.gradle.kts")
                exclude(untracked)
            }
        )
        ktfmt(libs.findVersion("ktfmt").get().requiredVersion).kotlinlangStyle()
    }
}

// Go: gofmt and go vet come with Go. tools/go.mod pins Staticcheck, which may need
// a newer Go than the CLI, so its build may download that toolchain.
val goSources = fileTree(goModule) { include("**/*.go", "go.mod") }
val goFormatSources = goSources.matching { include("**/*.go") }

val goFormatCheck =
    tasks.register<GoFormat>("goFormatCheck") {
        group = "verification"
        description = "Check Go formatting with gofmt."
        sources.from(goFormatSources)
        write = false
    }
val goFormat =
    tasks.register<GoFormat>("goFormat") {
        group = "formatting"
        description = "Format Go sources with gofmt."
        sources.from(goFormatSources)
        write = true
    }
val goVet =
    tasks.register<GoVet>("goVet") {
        group = "verification"
        description = "Run go vet on the default and embedded builds for each release OS."
        moduleDir = goModule
        sources.from(goSources)
        dependsOn("bundle")
        tags = goEmbedTags
        targets = goTargets
    }
val staticcheckBinary = layout.buildDirectory.file("tools/staticcheck")
val buildStaticcheck =
    tasks.register<Exec>("buildStaticcheck") {
        description = "Build the Staticcheck version pinned in tools/go.mod."
        workingDir(tools)
        inputs.files(tools.file("go.mod"), tools.file("go.sum"))
        outputs.file(staticcheckBinary)
        environment("GOTOOLCHAIN", "auto")
        commandLine(
            "go",
            "build",
            "-o",
            staticcheckBinary.get().asFile,
            "honnef.co/go/tools/cmd/staticcheck",
        )
    }
val staticcheck =
    tasks.register<Staticcheck>("staticcheck") {
        group = "verification"
        description = "Run Staticcheck on the default and embedded builds together."
        dependsOn(buildStaticcheck)
        moduleDir = goModule
        sources.from(goSources)
        binary = staticcheckBinary
        dependsOn("bundle")
        tags = goEmbedTags
    }

// JavaScript and TypeScript: tools/package-lock.json pins oxfmt, oxlint and the
// Ultracite presets that oxfmt.config.mts, oxlint.config.mts and
// web/oxlint.config.mts extend. They stay out of the release manifest in
// package.json.
val nodeModules = tools.dir("node_modules")
val installNodeTools =
    tasks.register<Exec>("installNodeTools") {
        description = "Install the oxc tools and presets pinned in tools/package-lock.json."
        workingDir(tools)
        inputs.files(tools.file("package.json"), tools.file("package-lock.json"))
        outputs.file(nodeModules.file(".package-lock.json"))
        commandLine("npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    }

fun oxc(name: String, configure: Exec.() -> Unit) =
    tasks.register<Exec>(name) {
        dependsOn(installNodeTools)
        workingDir(layout.projectDirectory)
        configure()
    }

val jsLint =
    oxc("jsLint") {
        group = "verification"
        description = "Lint JavaScript and TypeScript with oxlint."
        commandLine(
            listOf("node", nodeModules.file("oxlint/bin/oxlint").asFile.path, "--deny-warnings") +
                jsDirs +
                jsConfigs
        )
    }
val jsFormatCheck =
    oxc("jsFormatCheck") {
        group = "verification"
        description = "Check JavaScript and TypeScript formatting with oxfmt."
        commandLine(
            listOf("node", nodeModules.file("oxfmt/bin/oxfmt").asFile.path, "--check") + jsSources
        )
    }
val jsFormat =
    oxc("jsFormat") {
        group = "formatting"
        description = "Format JavaScript and TypeScript with oxfmt."
        commandLine(
            listOf("node", nodeModules.file("oxfmt/bin/oxfmt").asFile.path, "--write") + jsSources
        )
    }

tasks.register("format") {
    group = "formatting"
    description = "Format Java, Gradle Kotlin scripts, Go, JavaScript and TypeScript sources."
    dependsOn("spotlessApply", goFormat, jsFormat)
}

tasks.named("check") { dependsOn(goFormatCheck, goVet, staticcheck, jsLint, jsFormatCheck) }
