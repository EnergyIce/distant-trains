plugins {
    id("java")
    id("net.neoforged.moddev.legacyforge")
}

group = "io.github.energyice"
version = property("overlay_version") as String
base.archivesName = "bluemap-trackoverlay-${property("minecraft_version")}-forge"

java.toolchain.languageVersion = JavaLanguageVersion.of(17)
//BlueMap is built for Java 21 (servers running it need 21 anyway), so compile with 21 to read its classes, but keep
// the mod's own bytecode at 17 like Minecraft 1.20.1
tasks.withType<JavaCompile>().configureEach {
    javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(21) }
    options.release = 17
}

repositories {
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") { name = "Modrinth" } }
        filter { includeGroup("maven.modrinth") }
    }
    //Ponder, which carries Catnip (Create's config base)
    exclusiveContent {
        forRepository { maven("https://maven.createmod.net") { name = "Create" } }
        filter { includeGroup("net.createmod.ponder") }
    }
    //BlueMap's vector types (inside its jar as a nested jar)
    mavenCentral()
}

legacyForge {
    version = "${property("minecraft_version")}-${property("forge_version")}"
    mods {
        register("bluemap_trackoverlay") {
            sourceSet(sourceSets["main"])
        }
        register("distanttrains_link") {
            sourceSet(project(":link").sourceSets["main"])
        }
    }
}

dependencies {
    modCompileOnly("maven.modrinth:create:${property("create_version")}")
    modCompileOnly("maven.modrinth:bluemap:${property("bluemap_version")}")
    compileOnly("com.flowpowered:flow-math:1.0.3")
    //Bundled inside Create's jar at runtime
    modCompileOnly("net.createmod.ponder:Ponder-Forge-${property("minecraft_version")}:${property("ponder_version")}") { isTransitive = false }
    implementation(project(":link"))
    jarJar(project(":link"))
}

tasks.jar {
    manifest.attributes("Implementation-Version" to project.version)
}
