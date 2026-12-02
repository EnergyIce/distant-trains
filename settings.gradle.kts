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
//Shared with BlueMap Create Track Overlay (EnergyIce/Bluemap-3D-Trackoverlay, which has a copy), bundled inside both
include("link")
