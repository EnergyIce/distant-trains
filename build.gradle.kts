plugins {
    id("java")
    id("net.neoforged.moddev.legacyforge") version "2.0.141"
}

group = "io.github.energyice"
//-Pdev: a build with unfinished features (DistantTrains.IS_DEV_BUILD), not for release
version = property("mod_version") as String + if (providers.gradleProperty("dev").isPresent) "-dev" else ""
base.archivesName = "distant-trains-${property("minecraft_version")}-forge"

java.toolchain.languageVersion = JavaLanguageVersion.of(17)

repositories {
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") { name = "Modrinth" } }
        filter { includeGroup("maven.modrinth") }
    }
    //Ponder, which carries Catnip (Create's config base and config screen, its cached model buffers), and Flywheel
    // (the partial models Create draws tracks with)
    exclusiveContent {
        forRepository { maven("https://maven.createmod.net") { name = "Create" } }
        filter {
            includeGroup("net.createmod.ponder")
            includeGroup("dev.engine-room.flywheel")
        }
    }
}

legacyForge {
    version = "${property("minecraft_version")}-${property("forge_version")}"
    mods {
        register("distanttrains") {
            sourceSet(sourceSets["main"])
        }
        register("distanttrains_link") {
            sourceSet(project(":link").sourceSets["main"])
        }
    }
}

mixin {
    add(sourceSets["main"], "distanttrains.refmap.json")
    config("distanttrains.mixins.json")
}

dependencies {
    modCompileOnly("maven.modrinth:create:${property("create_version")}")
    //Optional: only its public API is used, and only when it is installed
    compileOnly("maven.modrinth:distanthorizons:${property("distanthorizons_version")}")
    //Bundled inside Create's jar at runtime
    modCompileOnly("net.createmod.ponder:Ponder-Forge-${property("minecraft_version")}:${property("ponder_version")}") { isTransitive = false }
    modCompileOnly("dev.engine-room.flywheel:flywheel-forge-${property("minecraft_version")}:${property("flywheel_version")}") { isTransitive = false }
    //Optional: skins on carriages (AwSkins), only touched when it is installed
    modCompileOnly("maven.modrinth:armourers-workshop:${property("armourersworkshop_version")}")
    //Shared with BlueMap Create Track Overlay, bundled inside the jar
    implementation(project(":link"))
    jarJar(project(":link"))
    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")
}

tasks.jar {
    manifest.attributes("Implementation-Version" to project.version, "MixinConfigs" to "distanttrains.mixins.json")
}
