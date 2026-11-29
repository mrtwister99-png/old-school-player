import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
}

/** Podporované ABI. arm64-v8a = telefony, x86_64 = emulátor, armeabi-v7a = starší 32bit telefony. */
val rustAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val ndkVersionPinned = "27.1.12297006"
val minSdkVersion = 26

android {
    namespace = "cz.osp.player"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    ndkVersion = ndkVersionPinned

    defaultConfig {
        applicationId = "cz.osp.player"
        minSdk = minSdkVersion
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += rustAbis }
    }

    buildTypes {
        release {
            optimization { enable = true }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

/** Přeloží Rust jádro (../../player-core) přes cargo-ndk pro všechna ABI. */
abstract class CargoNdkTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val crateSources: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val crateManifests: ConfigurableFileCollection

    @get:Internal
    abstract val crateDir: DirectoryProperty

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val platform: Property<Int>

    @get:Internal
    abstract val ndkDir: Property<String>

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun build() {
        val out = outDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val args = mutableListOf("cargo", "ndk")
        abis.get().forEach { args += listOf("-t", it) }
        args += listOf("-P", platform.get().toString(), "-o", out.absolutePath, "build", "--release")
        execOps.exec {
            workingDir(crateDir.get().asFile)
            commandLine(args)
            environment("ANDROID_NDK_HOME", ndkDir.get())
        }
    }
}

/** Zkopíruje společné UI (../../ui) a vestavěné skiny (../../skins) do assets. */
abstract class WebAssetsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val uiDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val skinsDir: DirectoryProperty

    @get:Input
    abstract val builtinSkins: ListProperty<String>

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun copy() {
        fs.sync {
            into(outDir)
            from(uiDir) { into("ui") }
            from(skinsDir) {
                into("skins")
                builtinSkins.get().forEach { include("$it/**") }
            }
        }
    }
}

val repoRoot = rootProject.layout.projectDirectory.dir("..")

val cargoNdkBuild = tasks.register<CargoNdkTask>("cargoNdkBuild") {
    crateDir.set(repoRoot.dir("player-core"))
    crateSources.set(repoRoot.dir("player-core/src"))
    crateManifests.from(repoRoot.file("player-core/Cargo.toml"), repoRoot.file("player-core/Cargo.lock"))
    abis.set(rustAbis)
    platform.set(minSdkVersion)
    ndkDir.set(androidComponents.sdkComponents.ndkDirectory.map { it.asFile.absolutePath })
    outDir.set(layout.buildDirectory.dir("generated/rustJniLibs"))
}

val webAssets = tasks.register<WebAssetsTask>("webAssets") {
    uiDir.set(repoRoot.dir("ui"))
    skinsDir.set(repoRoot.dir("skins"))
    builtinSkins.set(listOf("raster", "sleeve"))
    outDir.set(layout.buildDirectory.dir("generated/webAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoNdkBuild, CargoNdkTask::outDir)
        variant.sources.assets?.addGeneratedSourceDirectory(webAssets, WebAssetsTask::outDir)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.webkit)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
