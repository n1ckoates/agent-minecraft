import groovy.json.JsonSlurper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.Properties

// Run separately. Other tasks have already read the pins during Gradle configuration.
val pinsFile = file("minecraft.properties")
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
        fun sha1(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes))
        fun json(bytes: ByteArray) = JsonSlurper().parse(bytes) as Map<*, *>
        fun rows(value: Any?) = (value as List<*>).map { it as Map<*, *> }
        val manifest = json(fetch("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"))
        val id = (manifest["latest"] as Map<*, *>)["release"] as String
        check(id.matches(Regex("[0-9]+(\\.[0-9]+)+"))) { "Unexpected release identifier: $id" }
        val release = rows(manifest["versions"]).single { it["id"] == id && it["type"] == "release" }
        val hash = release["sha1"] as String
        check(hash.matches(Regex("[0-9a-f]{40}")))
        val metadata = fetch("https://piston-meta.mojang.com/v1/packages/$hash/$id.json")
        check(sha1(metadata) == hash) { "Minecraft metadata checksum mismatch" }
        val game = json(metadata)
        check(game["id"] == id && game["type"] == "release")
        val java = (game["javaVersion"] as Map<*, *>)["majorVersion"] as Int
        check(java > 0)
        val pins = linkedMapOf("minecraft.version" to id, "minecraft.sha1" to hash, "java.version" to java.toString())


        val old = Properties().apply { pinsFile.inputStream().use { load(it) } }
        val changes = pins.filter { (key, value) -> old.getProperty(key) != value }
        if (changes.isEmpty()) {
            logger.lifecycle("Minecraft $id is up to date. No pins changed.")
        } else {
            val temp = Files.createTempFile(pinsFile.parentFile.toPath(), "minecraft-", ".tmp")
            try {
                Files.writeString(temp, pins.entries.joinToString("\n", postfix = "\n") { "${it.key}=${it.value}" })
                Files.move(temp, pinsFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
            changes.forEach { (key, value) -> logger.lifecycle("$key  ${old[key]} -> $value") }
            logger.lifecycle("Minecraft $id requires JDK $java. Next run ./gradlew test installDist, then ./gradlew smokeTest.")
        }
    }
}
