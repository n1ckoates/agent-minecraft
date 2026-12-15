# Working on mcpreview

Work on main. Read the README and the repository skill. Use the JDK in `minecraft.properties` and run `./gradlew test installDist` after changes. Try the CLI from a separate project's directory. Keep previews independent of any particular game, server or checkout. Avoid launching a Minecraft client or server. Keep local downloads, assets, renders, world data and credentials out of Git.

Preserve the difference between model approximations and real shader results. Test on small generic fixtures plus a real build or pack when available. Inspect rendered PNGs, including lighting and camera orientation. Verify both GPU backends for changes to post effects. Keep diagnostics on stderr, command results on stdout and inputs read-only. Update the help, README and project skill with changes in behavior.

Treat the launcher cache as shared user data. Use a fresh absolute `MINECRAFT_HOME` when testing downloads, corruption or concurrent installs. Never replace conflicting launcher files or touch accounts, profiles or personal game data. Keep test fixtures and tool state outside the shared cache.

## Minecraft upgrades

Maintain one stable release. Keep release pins in `minecraft.properties`. Run `./gradlew updateMinecraft` by itself, inspect the diff, select the required JDK and run `./gradlew test installDist`. Use `mcpreview --version` from a consuming directory. Use the installer's ordered classpath throughout. Never glob cached JARs, which can include earlier releases.

Check registry defaults, pack codecs, item definitions, NBT layouts, display transforms and shader uniforms for changed assumptions. Run `./gradlew smokeTest` on a desktop with Vulkan and OpenGL. Inspect `build/smoke/contact-sheet.png` for orientation, lighting, missing geometry and effect order. Investigate differences before changing tolerances. Then try a real pack or save outside the checkout. Keep GPU checks manual.
