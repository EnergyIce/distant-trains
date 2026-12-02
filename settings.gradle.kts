pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.neoforged.net/releases/") { name = "NeoForged" }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "distant-trains"
//Shared by both mods below, bundled inside each of them
include("link")
//The BlueMap overlay, a server mod of its own
include("overlay")
