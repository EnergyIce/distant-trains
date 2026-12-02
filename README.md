# Distant Trains

A Forge 1.20.1 add-on for [Create](https://github.com/Creators-of-Create/Create) that shows Create trains beyond your render distance. They move smoothly along their tracks, get more detailed as they come closer, and hand over seamlessly to the real train once it loads in.

It works on any server running Create, with nothing installed on the server: the train positions come from the data Create already sends for its map integrations (Xaero's, JourneyMap, FTB Chunks).

## Features

- **Every train on the network**, drawn wherever its carriages are, however far away. With an LOD mod, trains end where its terrain ends.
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
- **Voxy support** ([1.20.1 Forge backport](https://github.com/EnergyIce/voxy)): trains fade into Voxy's distance fog like its terrain, are hidden past its LOD range and are hidden behind distant LOD hills. This goes through reflection only, the mod contains no Voxy code and runs fine without it.
- **Optional server part**: `/distanttrains bake` sends every carriage on the network to your client, so you get detailed LODs of trains you have never been near.
- **BlueMap integration** on servers running [BlueMap](https://bluemap.bluecolored.de/): Create's tracks, trains and stations on the web map, with carriages in full detail up close. See [BlueMap](#bluemap).
- **Settings in Create's style**, with Create's config screen.

## Requirements

- Minecraft 1.20.1 with Forge 47 or newer
- Create 6.0 or newer, on the client and the server

Optional: [Voxy for Forge 1.20.1](https://github.com/EnergyIce/voxy) for LOD terrain. Voxy itself only targets newer Minecraft versions; this backport is the build Distant Trains is made to work with.

## Installation

Put the jar into the `mods` folder of your client. That's all you need on any server running Create.

To use `/distanttrains bake` or the BlueMap integration, the server needs the same jar too. For full-detail carriages on BlueMap, at least one player with the jar has to be online now and then. Either side works without the other; the extra network channel is only used when both have the mod. In singleplayer it is always available.

## BlueMap

With Distant Trains and BlueMap 5 both installed on the server, BlueMap's web map shows Create's railways. Nothing needs setting up; it starts with BlueMap.

- **Flat view**: Create's own train map style. Tracks are white lines with a black border, and trains are Create's map sprites in their map colours, one pixel per block. Trains waiting at a signal get Create's signal sign.
- **3D views**: tracks are white bars with black borders, across the whole map, not only in BlueMap's high-detail area. Carriages are boxes in the train's map colour, sized to their real blocks, with a small gap between carriages.
- **Full-detail carriages**: inside BlueMap's high-detail area, carriages show their real blocks the way the game draws them, including bogeys, doors and copycats. Players' clients with Distant Trains bake them (see below).
- **Stations** are Create's station arrows, one pixel per block, turned the way the station faces.
- **Hovering** a train shows what Create's map shows about it (name, owner, destination, signal and fuel state, warnings), in BlueMap's label style. Hovering a station shows its name.
- **Search**: trains and stations are listed in BlueMap's marker menu and found by its search.
- The marker menu switches tracks, trains and stations on and off separately.

### Full-detail carriages

The server can't draw blocks itself, so it asks players' clients. When a player with Distant Trains is online, the server sends their client one carriage's blocks at a time. The client bakes the carriage as it would draw it up close and sends the model back. Nobody needs to be near the trains, and it runs within the client's `bakesPerSecond` budget. Each carriage is baked once and stored in `<world>/distanttrains/models/`, so it survives restarts. Carriages without a model yet stay boxes.

The server checks every model it receives before it goes on the map: sizes and numbers must be in range, and the texture must be a real PNG, which the server re-encodes so only its pixels are published. It can't check that a model really looks like the carriage. On a public server, set `modelPermissionLevel` so that only players you trust are asked. Players can opt out with `bakeModelsForServer` in their client config.

## Server command

| Command | What it does |
|---|---|
| `/distanttrains bake` | Sends you every carriage on the rail network that your client hasn't stored yet. A boss bar shows the progress. |
| `/distanttrains bake force` | Sends all carriages again, replacing what your client has stored. |
| `/distanttrains bake cancel` | Stops a bake that is running. |

Carriages are sent the way Create sends them to players standing next to the train, so nothing private (like chest contents) leaves the server. They go out a few per tick to keep the load low. Who may use the command and how fast it sends are server settings.

## Configuration

Open the settings through the Config button in the mod list, or edit the files:

- `config/distanttrains-client.toml`: everything about drawing trains: the detail level limits, dots and boxes, smoothing and handover timing, the Voxy integration, the carriage cache, and whether to bake carriages for the server's BlueMap.
- `<world>/serverconfig/distanttrains-server.toml`: permission level and pace of `/distanttrains bake`, and the BlueMap integration: flat and 3D views, stations, update rates, track size, carriage measuring, full-detail carriages and who may send their models.

Changes apply immediately.

## Carriage cache

Carriages you see up close, or receive through `/distanttrains bake`, are stored in `.minecraft/distanttrains/carriages/`, one small file per carriage. Train ids are unique, so the folder serves every server and world. Deleting it is safe: carriages show as boxes again until you see them up close.

## Known limitations

- Shaderpacks (Oculus) are untested.
- Parts drawn by block entity renderers (bogeys, sliding doors) are frozen in place in the detailed models.
- Armourer's Workshop skins only show on the real carriages up close, not in any detail level: AW draws them through its own render pipeline, which can't be recorded. Its invisible skin blocks (often used as hitboxes for floating text and logos) are left out of the detail levels.
- The Voxy integration is made for the [1.20.1 Forge backport](https://github.com/EnergyIce/voxy). If it doesn't recognise a Voxy build, it logs one warning and turns itself off; trains then show without fog and range limit.
- Distant Horizons isn't supported yet.
- On BlueMap, full-detail carriages only show in its high-detail area; further out they are boxes. Parts drawn by block entity renderers are frozen there too.

## Building

```sh
./gradlew build
```

The jar ends up in `build/libs/`. The Gradle wrapper sets up the JDKs by itself: the mod targets Java 17, but it is compiled with a Java 21 compiler because BlueMap's classes are Java 21.

## License

[MIT](LICENSE). This covers Distant Trains' own code only; Create, Voxy, BlueMap, Forge and Minecraft keep their own licenses.
