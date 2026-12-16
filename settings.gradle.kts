pluginManagement { includeBuild("build-logic") }

rootProject.name = "agent-minecraft"

// The Fabric mod and the offline renderer are ordinary sibling Java projects.
// The root project resolves Minecraft, then bundles both JARs into the Go CLI.
include("mod", "preview")

project(":mod").projectDir = file("java/mod")

project(":preview").projectDir = file("java/preview")
