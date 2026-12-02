plugins {
    id("java")
    id("net.neoforged.moddev.legacyforge")
}

group = "io.github.energyice"
version = property("link_version") as String
base.archivesName = "distant-trains-link-${property("minecraft_version")}-forge"

java.toolchain.languageVersion = JavaLanguageVersion.of(17)

repositories {
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") { name = "Modrinth" } }
        filter { includeGroup("maven.modrinth") }
    }
    //Ponder, which carries Catnip (Create's own helper types)
    exclusiveContent {
        forRepository { maven("https://maven.createmod.net") { name = "Create" } }
        filter { includeGroup("net.createmod.ponder") }
    }
}

legacyForge {
    version = "${property("minecraft_version")}-${property("forge_version")}"
    mods {
        register("distanttrains_link") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    modCompileOnly("maven.modrinth:create:${property("create_version")}")
    //Bundled inside Create's jar at runtime
    modCompileOnly("net.createmod.ponder:Ponder-Forge-${property("minecraft_version")}:${property("ponder_version")}") { isTransitive = false }
}

tasks.jar {
    manifest.attributes("Implementation-Version" to project.version)
}
