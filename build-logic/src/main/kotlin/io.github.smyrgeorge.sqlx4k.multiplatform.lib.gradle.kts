import io.github.smyrgeorge.sqlx4k.multiplatform.Utils
import io.github.smyrgeorge.sqlx4k.rust.CargoBuildService
import java.lang.System.getenv
import org.gradle.nativeplatform.platform.internal.ArchitectureInternal
import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform
import org.gradle.nativeplatform.platform.internal.DefaultOperatingSystem
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

val os: DefaultOperatingSystem = DefaultNativePlatform.getCurrentOperatingSystem()
val arch: ArchitectureInternal = DefaultNativePlatform.getCurrentArchitecture()

/**
 * Represents the file extension used for executable files.
 */
val exeExt: String = when {
    os.isWindows -> ".exe"
    else -> ""
}

/**
 * Represents the path to the Rust cargo binary used to build the project.
 */
val cargo: String = when {
    os.isWindows -> getenv("USERPROFILE")
    else -> getenv("HOME")
}?.let(::File)
    ?.resolve(".cargo/bin/cargo$exeExt")?.absolutePath
    ?: throw GradleException("Rust cargo binary is required to build project but it wasn't found.")

plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

extensions.configure<KotlinMultiplatformExtension> {
    val targets = Utils.targetsOf(project)
    val availableTargets = mapOf(
        Pair("jvm") {
            jvm {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_21)
                }
            }
        },
        Pair("iosArm64") { iosArm64 { rust("aarch64-apple-ios") } },
        Pair("iosSimulatorArm64") { iosSimulatorArm64 { rust("aarch64-apple-ios-sim") } },
        Pair("androidNativeArm64") { androidNativeArm64 { rust("aarch64-linux-android") } },
        Pair("androidNativeX64") { androidNativeX64 { rust("x86_64-linux-android") } },
        Pair("macosArm64") { macosArm64 { rust("aarch64-apple-darwin") } },
        Pair("linuxArm64") { linuxArm64 { rust("aarch64-unknown-linux-gnu") } },
        Pair("linuxX64") { linuxX64 { rust("x86_64-unknown-linux-gnu") } },
        Pair("mingwX64") { mingwX64 { rust("x86_64-pc-windows-gnu") } },
    )

    targets.forEach {
        println("Enabling target $it")
        availableTargets[it]?.invoke()
    }

    // The browser target, for the modules that support it (see Utils.isWasmJsEnabled). Tests run in headless Chrome.
    if (Utils.isWasmJsEnabled(project)) {
        @OptIn(ExperimentalWasmDsl::class)
        wasmJs {
            browser {
                testTask {
                    useKarma { useChromeHeadless() }
                }
            }
        }
    }

    applyDefaultHierarchyTemplate()
}

/**
 * Configures Rust integration for the given Kotlin Native Target.
 *
 * @param target Specifies the target triple for the Rust compilation (e.g., "x86_64-pc-windows-gnu").
 */
fun KotlinNativeTarget.rust(target: String) {
    val tasks = project.tasks
    fun file(path: String) = project.projectDir.resolve(path)

    compilations["main"].cinterops {
        create("ffi") {
            val defFile = if (target == "x86_64-pc-windows-gnu") {
                file("src/nativeInterop/cinterop/sqlx4k-mingwX64.def")
            } else {
                file("src/nativeInterop/cinterop/sqlx4k.def")
            }
            definitionFile.set(defFile)

            // Rust sources whose changes should trigger a rebuild — everything under src/rust except
            // the cargo `target/` output directory (to avoid input/output overlap).
            val rustSources = project.fileTree(file("src/rust")) {
                include("Cargo.toml", "Cargo.lock", "build.rs", "cbindgen.toml")
                include("src/**")
            }
            // The static library cinterop links, read from the def's `staticLibraries = lib<crate>.a`.
            // Declaring it as the task output lets Gradle mark the task UP-TO-DATE and skip cargo when
            // the sources are unchanged, instead of re-running cargo on every build.
            val staticLib = defFile.readLines()
                .firstOrNull { it.trimStart().startsWith("staticLibraries") }
                ?.substringAfter('=')?.trim()
                ?: error("No `staticLibraries` entry in ${defFile.name}")

            // Every cargo build rewrites the cbindgen header this cinterop reads, so the cargo tasks of all
            // targets and the cinterop tasks never run concurrently (see CargoBuildService).
            val cargoLock = CargoBuildService.of(project)
            val cargoTask = tasks.register<Exec>("cargo-$target") {
                group = "rust"
                description = "Builds the Rust crate's static library ($staticLib) for $target, " +
                        "linked by the Kotlin/Native cinterop."
                inputs.files(rustSources).withPathSensitivity(PathSensitivity.RELATIVE)
                outputs.file(file("src/rust/target/$target/release/$staticLib"))
                usesService(cargoLock)
                commandLine(
                    cargo,
                    "build",
                    "--manifest-path", file("src/rust/Cargo.toml").absolutePath,
                    "--target=$target",
                    "--release"
                )
            }
            // cinterop embeds the static library into the klib, so it must re-run whenever cargo rebuilds it.
            // Otherwise, a change to the Rust sources alone would keep linking the previous library.
            tasks.getByName(interopProcessingTaskName) {
                dependsOn(cargoTask)
                inputs.files(cargoTask).withPropertyName("rustStaticLibrary").withPathSensitivity(PathSensitivity.NONE)
                usesService(cargoLock)
            }
        }
    }
}
