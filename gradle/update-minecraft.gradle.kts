import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

// Run separately. Other tasks have already read the pins during Gradle configuration.
val pinsFile = file("package.json")

tasks.register("updateMinecraft") {
    group = "maintenance"
    description = "Resolve the latest stable Minecraft release and atomically refresh the pins."
    doLast {
        check(gradle.taskGraph.allTasks.size == 1) { "Run ./gradlew updateMinecraft on its own." }
        check(!gradle.startParameter.isOffline) { "Updating Minecraft requires network access." }
        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
        fun fetch(url: String): ByteArray {
            val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(45)).build()
            val response = http.send(request, BodyHandlers.ofByteArray())
            check(response.statusCode() == 200) { "HTTP ${response.statusCode()} fetching $url" }
            return response.body()
        }
        fun sha1(bytes: ByteArray) =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes))
        fun json(bytes: ByteArray) = JsonSlurper().parse(bytes) as Map<*, *>
        fun rows(value: Any?) = (value as List<*>).map { it as Map<*, *> }
        val manifest =
            json(fetch("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"))
        val id = (manifest["latest"] as Map<*, *>)["release"] as String
        check(id.matches(Regex("[0-9]+(\\.[0-9]+)+"))) { "Unexpected release identifier: $id" }
        val release =
            rows(manifest["versions"]).single { it["id"] == id && it["type"] == "release" }
        val hash = release["sha1"] as String
        check(hash.matches(Regex("[0-9a-f]{40}")))
        val metadata = fetch("https://piston-meta.mojang.com/v1/packages/$hash/$id.json")
        check(sha1(metadata) == hash) { "Minecraft metadata checksum mismatch" }
        val game = json(metadata)
        check(game["id"] == id && game["type"] == "release")
        val java = (game["javaVersion"] as Map<*, *>)["majorVersion"] as Int
        check(java > 0)

        val api = "https://meta.fabricmc.net/v2/versions/loader/$id"
        val loader =
            rows(JsonSlurper().parse(fetch(api)))
                .map { it["loader"] as Map<*, *> }
                .firstOrNull { it["stable"] == true }
                ?: error("No stable Fabric Loader for Minecraft $id")
        val version = loader["version"] as String
        check(version.matches(Regex("[0-9]+(\\.[0-9]+)+")))
        val profile = json(fetch("$api/$version/profile/json"))
        check(
            profile["inheritsFrom"] == id &&
                rows(profile["libraries"]).any {
                    it["name"] == "net.fabricmc:fabric-loader:$version"
                }
        ) {
            "Fabric profile does not match Minecraft $id and Loader $version"
        }
        val url =
            "https://maven.fabricmc.net/net/fabricmc/fabric-loader/$version/fabric-loader-$version.jar"
        val jar = fetch(url)
        val checksum = fetch("$url.sha1").decodeToString().trim()
        check(jar.isNotEmpty() && sha1(jar) == checksum) { "Fabric Loader checksum mismatch" }
        val pins =
            linkedMapOf(
                "version" to id,
                "sha1" to hash,
                "java" to java,
                "fabricLoader" to
                    linkedMapOf("version" to version, "sha1" to checksum, "size" to jar.size),
            )
        val pkg = json(pinsFile.readBytes()).entries.associate { it.key as String to it.value }
        val old = pkg["minecraft"] as Map<*, *>
        if (old == pins) {
            logger.lifecycle("Minecraft $id is up to date. No pins changed.")
            return@doLast
        }

        val gameChanged = old["version"] != id
        val change = file(".changeset/minecraft-$id.md")
        val temp = Files.createTempFile(pinsFile.parentFile.toPath(), "minecraft-", ".tmp")
        try {
            val updated = pkg + ("minecraft" to pins)
            val json =
                JsonOutput.prettyPrint(JsonOutput.toJson(updated)).lines().joinToString("\n") {
                    " ".repeat(it.takeWhile { c -> c == ' ' }.length / 2) + it.trimStart()
                }
            Files.writeString(temp, json + "\n")
            if (gameChanged) {
                change.parentFile.mkdirs()
                val note =
                    "---\ndefault: major\n---\n\n# Target Minecraft $id\n\n" +
                        "Client control and offline previews now require Minecraft $id and Java $java.\n"
                if (change.exists()) {
                    check(change.readText().lines().contains("default: major")) {
                        "Expected major bump in $change"
                    }
                } else {
                    Files.writeString(change.toPath(), note, CREATE_NEW)
                }
            }
            Files.move(temp, pinsFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        logger.lifecycle(
            "Updated package.json for Minecraft $id, Java $java and Fabric Loader $version."
        )
    }
}
