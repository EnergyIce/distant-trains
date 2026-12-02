plugins {
    id("java")
    id("net.neoforged.moddev.legacyforge") version "2.0.141"
}

version = property("mod_version") as String
base.archivesName = "distant-trains-${property("minecraft_version")}-forge"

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
    //Ponder, which carries Catnip (Create's config base and config screen)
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
        register("distanttrains") {
            sourceSet(sourceSets["main"])
        }
    }
}

mixin {
    add(sourceSets["main"], "distanttrains.refmap.json")
    config("distanttrains.mixins.json")
}

dependencies {
    modCompileOnly("maven.modrinth:create:${property("create_version")}")
    //Optional: the BlueMap integration only loads when BlueMap is installed
    modCompileOnly("maven.modrinth:bluemap:${property("bluemap_version")}")
    compileOnly("com.flowpowered:flow-math:1.0.3")
    //Bundled inside Create's jar at runtime
    modCompileOnly("net.createmod.ponder:Ponder-Forge-${property("minecraft_version")}:${property("ponder_version")}") { isTransitive = false }
    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")
}

tasks.jar {
    manifest.attributes("Implementation-Version" to project.version, "MixinConfigs" to "distanttrains.mixins.json")
}
