// Package bundle exposes the release pins and Java components that ship
// inside the agent-minecraft binary.
//
// Gradle's bundle task writes package.json, agent-minecraft-mod.jar and
// preview.jar beside these sources. Those files are ignored by Git. Builds
// with the embedded tag include them. Other builds, such as the Gradle
// bootstrap and go test, leave every value nil and read package.json from
// the checkout instead.
package bundle
