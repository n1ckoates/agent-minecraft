# Working on mcpreview

Work on main. Read the README and the repository skill. Use Java 25 and run `./gradlew test installDist` after changes. Try the CLI from a separate project's directory. Keep previews independent of any particular game, server or checkout. Avoid launching a Minecraft client or server. Keep local downloads, assets, renders, world data and credentials out of Git.

Preserve the difference between model approximations and real shader results. Test on small generic fixtures plus a real build or pack when available. Inspect rendered PNGs, including lighting and camera orientation. Verify both GPU backends for changes to post effects. Keep diagnostics on stderr, command results on stdout and inputs read-only. Update the help, README and project skill with changes in behavior.
