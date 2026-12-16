package agentminecraft

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/** Lists files that gofmt would change, or rewrites them when [write] is set. */
abstract class GoFormat : DefaultTask() {
    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input abstract val write: Property<Boolean>

    @get:Inject protected abstract val exec: ExecOperations

    @TaskAction
    fun run() {
        val files = sources.files.map { it.absolutePath }.sorted()
        if (files.isEmpty()) return
        val output = ByteArrayOutputStream()
        exec.exec {
            commandLine(listOf("gofmt", if (write.get()) "-w" else "-l") + files)
            standardOutput = output
        }
        val changed = output.toString().trim()
        if (changed.isNotEmpty()) {
            throw GradleException(
                "gofmt would reformat these files. Run ./gradlew format.\n$changed"
            )
        }
    }
}

/** Runs go vet once for each build configuration and target OS. */
abstract class GoVet : DefaultTask() {
    @get:Internal abstract val moduleDir: DirectoryProperty

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** Build tags for the embedded build. The default build uses no tags. */
    @get:Input abstract val tags: ListProperty<String>

    @get:Input abstract val targets: ListProperty<String>

    @get:Inject protected abstract val exec: ExecOperations

    @TaskAction
    fun run() {
        val embedded =
            listOf("-tags=${tags.get().joinToString(",")}")
        for (goos in targets.get()) {
            for (flags in listOf(emptyList(), embedded)) {
                logger.lifecycle("go vet GOOS=$goos ${flags.firstOrNull() ?: ""}".trim())
                exec.exec {
                    workingDir(moduleDir)
                    environment("GOOS", goos)
                    commandLine(listOf("go", "vet") + flags + "./...")
                }
            }
        }
    }
}

/**
 * Runs Staticcheck over the default and embedded builds together. Merging the results reports an
 * identifier as unused only when no build uses it.
 */
abstract class Staticcheck : DefaultTask() {
    @get:Internal abstract val moduleDir: DirectoryProperty

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val binary: RegularFileProperty

    @get:Input abstract val tags: ListProperty<String>

    @get:Inject protected abstract val exec: ExecOperations

    @TaskAction
    fun run() {
        val matrix =
            "default:\nembedded: GOFLAGS=-tags=${tags.get().joinToString(",")}\n"
        exec.exec {
            workingDir(moduleDir)
            commandLine(binary.get().asFile, "-matrix", "./...")
            standardInput = ByteArrayInputStream(matrix.toByteArray())
        }
    }
}
