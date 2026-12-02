# BlueMap Create Track Overlay

A server mod for Minecraft 1.20.1 (Forge) that shows [Create](https://github.com/Creators-of-Create/Create)'s railways on [BlueMap](https://bluemap.bluecolored.de/)'s web map: tracks, trains and stations, with carriages in full detail up close. Players don't need it.

## Features

- **Flat view**: Create's own train map style. Tracks are white lines with a black border, and trains are Create's map sprites in their map colours, one pixel per block. Trains waiting at a signal get Create's signal sign.
- **3D views**: tracks are white bars with black borders, across the whole map, not only in BlueMap's high-detail area. Carriages are boxes in the train's map colour, sized to their real blocks, with a small gap between carriages.
- **Full-detail carriages**: inside BlueMap's high-detail area, carriages show their real blocks the way the game draws them, including bogeys, doors and copycats. Players' clients with [Distant Trains](../README.md) bake them (see below).
- **Stations** are Create's station arrows, one pixel per block, turned the way the station faces.
- **Hovering** a train shows what Create's map shows about it (name, owner, destination, signal and fuel state, warnings), in BlueMap's label style. Hovering a station shows its name.
- **Search**: trains and stations are listed in BlueMap's marker menu and found by its search.
- The marker menu switches tracks, trains and stations on and off separately.

## Requirements

- Minecraft 1.20.1 with Forge 47 or newer
- Create 6.0 or newer
- BlueMap 5
- Java 21 (BlueMap needs it anyway)

## Installation

Put the jar into the server's `mods` folder, next to Create and BlueMap. Nothing needs setting up; it starts with BlueMap. It works in singleplayer too.

## Full-detail carriages

The server can't draw blocks itself, so it asks players' clients. When a player with Distant Trains is online, the server sends their client one carriage's blocks at a time. The client bakes the carriage as it would draw it up close and sends the model back. Nobody needs to be near the trains, and it runs within the client's `bakesPerSecond` budget. Each carriage is baked once and stored in `<world>/bluemap_trackoverlay/models/`, so it survives restarts. Carriages without a model yet stay boxes. Without any player with Distant Trains, all carriages stay boxes.

The server checks every model it receives before it goes on the map: sizes and numbers must be in range, and the texture must be a real PNG, which the server re-encodes so only its pixels are published. It can't check that a model really looks like the carriage. On a public server, set `modelPermissionLevel` so that only players you trust are asked. Players can opt out with `bakeModelsForServer` in their Distant Trains client config.

The overlay and Distant Trains talk through Distant Trains Link (`distanttrains_link`), a small shared part inside both jars. Forge loads it once.

## Configuration

`<world>/serverconfig/bluemap_trackoverlay-server.toml`: flat and 3D views, stations, update rates, track size, carriage measuring, full-detail carriages and who may send their models.

## Known limitations

- Full-detail carriages only show in BlueMap's high-detail area; further out they are boxes. Parts drawn by block entity renderers are frozen in place.

## Building

From the repository root:

```sh
./gradlew :overlay:build
```

The jar ends up in `overlay/build/libs/`, with Distant Trains Link inside.

## License

[MIT](../LICENSE). This covers the mod's own code only; Create, BlueMap, Forge and Minecraft keep their own licenses. The web map uses Create's train map art, copied from the server's Create jar at runtime.
