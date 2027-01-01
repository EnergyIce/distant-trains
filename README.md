# Create: Distant Trains

A Forge 1.20.1 add-on for [Create](https://github.com/Creators-of-Create/Create) that puts Create trains on the terrain of your LOD mod ([Voxy Rework](https://github.com/EnergyIce/voxy-rework) or [Distant Horizons](https://modrinth.com/mod/distanthorizons)). They move smoothly along their tracks, get more detailed as they come closer, and hand over seamlessly to the real train once it loads in.

It works on any server running Create, with nothing installed on the server: the train positions come from the data Create already sends for its map integrations (Xaero's, JourneyMap, FTB Chunks).

## Features

- **Every train on the network, wherever you see terrain**: in loaded chunks and wherever your LOD mod has terrain, up to its render distance. Trains in places you have no LODs of stay hidden. Without an LOD mod, trains show within the game's own render distance and fade into its fog.
- **Smooth movement**. Carriages follow a spline through the latest position updates, so they stay on the rails through curves. Far away they are drawn slightly in the past for smoothness; right before the real carriages take over they catch up to near real time, so the handover doesn't jump.
- **Detail levels** for carriages you have seen up close once (they are stored on disk):

  | Level | What you see | Default: shown while |
  |---|---|---|
  | Full detail | The carriage's real blocks, including bogeys and doors drawn by block entity renderers | a block covers at least 3 pixels |
  | Outer shell | Only the outside, with each block's real shape (copycat panels and Framed Blocks keep theirs) and one colour per block; glass becomes solid, doors closed plates | at least 1 pixel |
  | Textured outline | A few boxes following the carriage's outline, textured with pictures of its outside | at least 0.5 pixels |
  | Measured box | One box of the carriage's exact size in its average colours | the carriage is at least 4 pixels long |
  | Dot | A small square in the train's map colour | beyond that |

  Carriages you have never seen up close show as boxes in the style of Create's train map (white roof, the train's map colour, outline, a white front end in driving direction), then as dots.
- **Copycats and Framed Blocks** show the block they imitate, Steam 'n' Rails bogeys their style.
- **Voxy support** ([Voxy Rework](https://github.com/EnergyIce/voxy-rework)): trains fade into Voxy's distance fog like its terrain, only show where it has LOD terrain and are hidden behind its hills and in tunnels under it, also far away and zoomed in. This goes through reflection only, the mod contains no Voxy code and runs fine without it.
- **Distant Horizons support**: the same with [Distant Horizons](https://modrinth.com/mod/distanthorizons): its far fog, its LOD terrain, and its hills and tunnels hiding trains. Through DH's public API, only when DH is installed. With both installed, Voxy's terrain is the one followed.
- **Optional server part**: `/distanttrains bake` sends every carriage on the network to your client, so you get detailed LODs of trains you have never been near.
- **Full-detail carriages on BlueMap**: on servers running [Create: Bluemap 3D Trackoverlay](https://github.com/EnergyIce/Bluemap-3D-Trackoverlay), your client bakes carriages for the web map, in the background and within its bake budget. Opt out with `bakeModelsForServer`.
- **Lit like their surroundings**. Trains are dark at night and in tunnels, and lit by lamps along the track, as far as your LOD mod has stored their light.
- **Light on resources**. Trains where no terrain shows are skipped right away, and only carriages on screen are drawn and built. Detailed models are built in the background and within a small time budget per frame, so zooming in or turning towards a busy station doesn't stall the game. Loaded trains within 512 blocks stay loaded when you look away (`keepLoadedDistance`). Farther ones are freed when they haven't been drawn for a while (detailed models after 5 minutes, set with `keepLoadedMinutes`, everything about a carriage after three times that) and come back from the carriage cache when needed, the closest first. The mod has its own `distanttrains` entry in the F3 profiler and in Spark.
- **Settings in Create's style**, with Create's config screen.
- **Performance presets** (Performance, Balanced, Quality) for the detail distances and how fast carriage models are built. Changing one of those settings switches back to Custom.

## Requirements

- Minecraft 1.20.1 with Forge 47 or newer
- Create 6.0 or newer, on the client and the server

For trains beyond the render distance, one LOD mod: [Voxy Rework](https://github.com/EnergyIce/voxy-rework) (Voxy itself only targets newer Minecraft versions; this rework has a Forge 1.20.1 build and is the one Create: Distant Trains is made to work with) or [Distant Horizons](https://modrinth.com/mod/distanthorizons) 3.3 or newer.

## Installation

Put the jar into the `mods` folder of your client. That's all you need on any server running Create.

To use `/distanttrains bake`, the server needs the same jar too. Either side works without the other; the extra network channel is only used when both have the mod. In singleplayer it is always available.

The BlueMap map is a separate server mod, [Create: Bluemap 3D Trackoverlay](https://github.com/EnergyIce/Bluemap-3D-Trackoverlay), and doesn't need Create: Distant Trains on the server. Both jars carry a small shared part, Create: Distant Trains Link (`distanttrains_link`), which Forge loads once.

## Server command

| Command | What it does |
|---|---|
| `/distanttrains bake` | Sends you every carriage on the rail network that your client hasn't stored yet. A boss bar shows the progress. |
| `/distanttrains bake force` | Sends all carriages again, replacing what your client has stored. |
| `/distanttrains bake cancel` | Stops a bake that is running. |

Carriages are sent the way Create sends them to players standing next to the train, so nothing private (like chest contents) leaves the server. They go out a few per tick to keep the load low. Who may use the command and how fast it sends are server settings.

## Configuration

Open the settings through the Config button in the mod list, or edit the files:

- `config/distanttrains-client.toml`: everything about drawing trains: the detail level limits, dots and boxes, smoothing and handover timing, the LOD mod integration, the carriage cache, and whether to bake carriages for a server's BlueMap.
- `<world>/serverconfig/distanttrains-server.toml`: permission level and pace of `/distanttrains bake`.

Changes apply immediately.

## Carriage cache

Carriages you see up close, or receive through `/distanttrains bake`, are stored in `.minecraft/distanttrains/carriages/`, one small file per carriage. Train ids are unique, so the folder serves every server and world. Deleting it is safe: carriages show as boxes again until you see them up close.

The folder cleans itself up: when you leave a world, carriages of trains that haven't existed in any world you played in for 60 days are deleted (trains taken apart, or servers you stopped playing on). Change the number of days with `deleteUnusedAfterDays`, or set it to 0 to keep everything.

## Known limitations

- With a shader pack (Oculus) or Fabulous graphics, far away trains in shallow tunnels can show through the ground. Shader packs are only tested with Solas and Voxy.
- From about 5000 blocks on, the LOD terrain itself gets coarse: without zooming in, trains a few blocks below the surface can show through there.
- Parts drawn by block entity renderers (bogeys, sliding doors) are frozen in place in the detailed models.
- Armourer's Workshop skins on carriages (made for AW 3.4.0-beta.3) show in the detail levels, but animated skins stand still. A skin the server hasn't sent within 30 seconds is left out.
- The Voxy integration is made for [Voxy Rework](https://github.com/EnergyIce/voxy-rework). If it doesn't recognise a Voxy build, it logs one warning and turns itself off; trains then only show within the game's render distance.
- A train follows the LOD terrain in steps of 64 blocks, so it can stick out a little past the edge of explored land.
- Detailed carriage models fade between the same distances as the LOD mod's fog, but along the game's own curve; boxes and dots follow the LOD mod's curve. Distant Horizons' height fog (off by default) isn't followed.
- The Distant Horizons integration logs one warning and turns itself off if its API changes in a way it doesn't know.

## Building

```sh
./gradlew build
```

The jar ends up in `build/libs/`, with Create: Distant Trains Link (`link/`) inside. The Gradle wrapper sets up Java 17 by itself.

Create: Bluemap 3D Trackoverlay bundles a copy of `link/`. Forge loads whichever copy has the higher version, so a change to it goes into both repositories, with `link_version` raised in both.

## License

[MIT](LICENSE). This covers Create: Distant Trains' own code only; Create, Voxy, Distant Horizons, Forge and Minecraft keep their own licenses.
