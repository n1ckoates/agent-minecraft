// Package bundle exposes the release pins and Java components that ship
// inside the agent-minecraft binary.
//
// Gradle's bundle task writes package.json, agent-minecraft-mod.jar and
// preview.jar beside these sources. Those files are ignored by Git. Builds
// with the embedded tag include them. Plain Go tests use nil values. The separate
// bootstrap command reads package.json directly from the checkout.
package bundle
