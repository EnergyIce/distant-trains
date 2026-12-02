/*
 * BlueMap Create Track Overlay: Create's railways on BlueMap.
 *
 * Loaded into BlueMap's web app by the BlueMap Create Track Overlay mod, which writes assets/bluemap_trackoverlay/data/<map>/tracks.json
 * and live.json. Two looks, both switchable in the server config:
 *  - flat view: Create's train map art. Tracks as white lines with a black border, one pixel per block, trains as
 *    Create's own sprites in their map colours (trainmap_sprite_sheet.png, copied from Create by the mod).
 *  - 3D views: tracks as white bars with black borders, carriages as boxes like the mod draws them in game: white
 *    roof, walls in the train's map colour, outlined in its dark colour, measured to the carriage's blocks where the
 *    server knows them. Inside BlueMap's hi-res area carriages show with their real blocks instead, once a player's
 *    client with Distant Trains has baked them the way the game draws them (models/<train>-<index>.dtm, see
 *    CarriageModelFormat in Distant Trains Link), lit like BlueMap's tiles by its day/night setting.
 * Stations are Create's station arrows in both, one pixel per block too. Hovering a train or station shows what
 * Create's map tells about it, in BlueMap's label style. Everything hangs in the "Create tracks" / "Create trains" /
 * "Create stations" marker sets, so BlueMap's marker menu switches them; the server adds invisible markers for trains
 * and stations to those sets, which BlueMap's search finds.
 */
(function () {
	"use strict";

	const BASE = "assets/bluemap_trackoverlay/";
	const TRACK_SET = "trackoverlay-tracks", TRAIN_SET = "trackoverlay-trains", STATION_SET = "trackoverlay-stations";
	const TILE = 256; // flat view: blocks per track texture
	const CHUNK = 256; // 3D view: blocks per track mesh
	// Unmeasured carriages, as in game: width, height, overhang past the outer anchors, air between carriages
	const BOX_WIDTH = 3.5, BOX_HEIGHT = 4, DEFAULT_OVERHANG = 1.5, COUPLING_GAP = 1, MAX_OVERHANG = 16, END_GAP = 0.5;
	// Create's train map sprites: 16x16 each; per rotation a column, per colour a block of 4 columns x 4 rows
	const SPRITE = 16, STEP_X = [0, 1, 2, 2, 3, -2, -2, -1], STEP_Z = [3, 2, 2, 1, 0, 1, 2, 2];
	// Create's signal sign and station arrows in widgets.png (straight and diagonal, and their hover highlights)
	const SIGNAL = {u: 81, v: 156, w: 5, h: 10};
	const STATION = [{u: 49, v: 156, size: 5}, {u: 56, v: 156, size: 5}], STATION_HIGHLIGHT = [{u: 63, v: 156, size: 7}, {u: 72, v: 156, size: 7}];
	// 3D tracks: black border on each side, as a share of the track width, and its height as a share of the bar's
	const TRACK_BORDER = 0.125, BORDER_HEIGHT = 0.6;
	// Beyond BlueMap's hi-res tiles: blocks plus share of the distance things on the track are drawn closer
	const PULL_BLOCKS = 1.5, PULL_SHARE = 0.004, HIRES_TILE = 32;

	class TrainMap {
		constructor(app) {
			this.app = app;
			this.viewer = app.mapViewer;
			const THREE = this.THREE = window.BlueMap.Three;

			this.tracks = new THREE.Group();
			this.trains = new THREE.Group();
			this.flatTracks = new THREE.Group();
			this.solidTracks = new THREE.Group();
			this.flatTrains = new THREE.Group();
			this.solidTrains = new THREE.Group();
			this.stations = new THREE.Group();
			this.tracks.add(this.flatTracks, this.solidTracks);
			this.trains.add(this.flatTrains, this.solidTrains);
			// x, z: middle of BlueMap's hi-res area, its half size (negative: none drawn)
			this.hires = {value: new THREE.Vector3(0, 0, -1)};

			this.sheet = this.texture(BASE + "trainmap_sprite_sheet.png", 512, 256);
			this.widgets = this.texture(BASE + "widgets.png", 256, 256);
			this.spriteMaterial = new THREE.MeshBasicMaterial({map: this.sheet, transparent: true, depthTest: false, depthWrite: false});
			this.signalMaterial = new THREE.MeshBasicMaterial({map: this.widgets, transparent: true, depthTest: false, depthWrite: false});
			this.flatStationMaterial = new THREE.MeshBasicMaterial({map: this.widgets, transparent: true, depthTest: false, depthWrite: false});
			this.solidStationMaterial = this.pulled(new THREE.MeshBasicMaterial({map: this.widgets, alphaTest: 0.5}));
			this.trackWhite = this.pulled(new THREE.MeshBasicMaterial({color: 0xffffff}));
			// Borders a few depth steps back, so a white top always wins over a border right at its height
			this.trackBlack = this.pulled(new THREE.MeshBasicMaterial({color: 0x000000, polygonOffset: true,
				polygonOffsetFactor: 1, polygonOffsetUnits: 4}));
			this.uvPlanes = new Map();
			this.materials = new Map();
			this.unitBox = new THREE.BoxGeometry(1, 1, 1).translate(0.5, 0.5, 0.5);
			this.unitEdges = new THREE.EdgesGeometry(this.unitBox);

			this.style = null;
			this.mapId = null;
			this.trackVersion = null;
			this.interval = 1000;
			this.state = new Map(); // train id -> {data, from, to, start, flat: [], solid: [], models: []}
			this.stationKey = "";
			this.hovered = null; // station id under the mouse, drawn highlighted

			// Hover box in BlueMap's own label style (and theme), placed in its map container like its labels
			this.tooltip = document.createElement("div");
			this.tooltip.className = "bm-marker-labelpopup";
			this.tooltip.style.cssText = "position:absolute;z-index:100;pointer-events:none;display:none;white-space:nowrap;";
			document.addEventListener("mousemove", e => this.hover(e));

			app.events.addEventListener("bluemapRenderFrame", () => this.onFrame());
			app.events.addEventListener("bluemapMapChanged", () => this.reset());
			setInterval(() => this.attach(), 250);
			this.poll();
		}

		// width, height: the image's usual size, for sprite coordinates until it has loaded
		texture(url, width, height) {
			const THREE = this.THREE;
			const texture = new THREE.TextureLoader().load(url, () => this.viewer.redraw());
			texture.magFilter = THREE.NearestFilter;
			texture.minFilter = THREE.LinearMipmapLinearFilter;
			texture.userData.size = [width, height];
			return texture;
		}

		// ---------------------------------------------------------------------------------------------------
		// Data
		// ---------------------------------------------------------------------------------------------------

		async fetchJson(file) {
			const response = await fetch(`${BASE}data/${encodeURIComponent(this.mapId)}/${file}?t=${Date.now()}`, {cache: "no-store"});
			if (!response.ok) throw new Error(`${file}: HTTP ${response.status}`);
			return response.json();
		}

		async poll() {
			try {
				const map = this.viewer.map;
				if (map) {
					if (this.mapId !== map.data.id) {
						this.reset();
						this.mapId = map.data.id;
					}
					const mapId = this.mapId;
					const live = await this.fetchJson("live.json");
					if (mapId === this.mapId) {
						if (live.trackVersion !== this.trackVersion) {
							const tracks = await this.fetchJson("tracks.json");
							if (mapId !== this.mapId) return;
							this.buildTracks(tracks);
							this.trackVersion = live.trackVersion;
						}
						this.interval = Math.max(250, live.interval || 1000);
						this.updateTrains(live.trains || []);
						this.updateStations(live.stations || []);
						this.viewer.redraw();
					}
				}
			} catch (e) {
				// No data for this map (yet): a dimension without tracks, or the server isn't running the mod
			} finally {
				setTimeout(() => this.poll(), this.interval);
			}
		}

		reset() {
			for (const group of [this.flatTracks, this.solidTracks]) this.clear(group, true);
			for (const id of [...this.state.keys()]) this.removeTrain(id);
			this.updateStations([]);
			this.mapId = null;
			this.trackVersion = null;
		}

		// ---------------------------------------------------------------------------------------------------
		// Tracks
		// ---------------------------------------------------------------------------------------------------

		buildTracks(data) {
			this.style = data;
			this.clear(this.flatTracks, true);
			this.clear(this.solidTracks, true);
			const paths = (data.paths || []).filter(p => p.points && p.points.length >= 6);
			if (data.flat) this.buildFlatTracks(paths);
			if (data.view3d) this.buildSolidTracks(paths, data.trackWidth, data.trackHeight);
		}

		// One pixel per block like Create's map: the blocks the track runs through in white, a black ring around
		// them. Lower tracks first, so one passing over another keeps its border across it.
		buildFlatTracks(paths) {
			const THREE = this.THREE;
			const tiles = new Map();
			const OUTLINE = 1, CORE = 2;
			const key = (x, z) => (x + 33554432) * 67108864 + (z + 33554432); // exact for |x|, |z| < 2^25
			const sorted = paths.map((p, i) => {
				let y = 0;
				for (let k = 1; k < p.points.length; k += 3) y += p.points[k];
				return {p, i, y: y / (p.points.length / 3)};
			}).sort((a, b) => a.y - b.y);

			for (const {p, i} of sorted) {
				const owner = i + 1, core = new Map(), pts = p.points, n = pts.length / 3;
				// 4-connected steps between the points, so diagonals become stairs without gaps
				let x0 = Math.floor(pts[0]), z0 = Math.floor(pts[2]), y0 = pts[1];
				core.set(key(x0, z0), {x: x0, z: z0, y: y0});
				for (let k = 1; k < n; k++) {
					const x1 = Math.floor(pts[k * 3]), z1 = Math.floor(pts[k * 3 + 2]), y1 = pts[k * 3 + 1];
					const dx = Math.abs(x1 - x0), dz = Math.abs(z1 - z0), sx = Math.sign(x1 - x0), sz = Math.sign(z1 - z0);
					const total = dx + dz || 1;
					let x = x0, z = z0, ix = 0, iz = 0;
					while (ix < dx || iz < dz) {
						if ((0.5 + ix) / dx < (0.5 + iz) / dz) { x += sx; ix++; } else { z += sz; iz++; }
						core.set(key(x, z), {x, z, y: y0 + (y1 - y0) * (ix + iz) / total});
					}
					x0 = x1; z0 = z1; y0 = y1;
				}
				const ring = new Map();
				for (const c of core.values()) for (let dx = -1; dx <= 1; dx++) for (let dz = -1; dz <= 1; dz++) {
					const k = key(c.x + dx, c.z + dz);
					if (!core.has(k) && !ring.has(k)) ring.set(k, {x: c.x + dx, z: c.z + dz, y: c.y});
				}
				const write = (c, kind) => {
					const tx = Math.floor(c.x / TILE), tz = Math.floor(c.z / TILE), tileKey = tx + "," + tz;
					let tile = tiles.get(tileKey);
					if (!tile) tiles.set(tileKey, tile = {tx, tz, maxY: -Infinity, kind: new Uint8Array(TILE * TILE),
						height: new Float32Array(TILE * TILE), owner: new Uint32Array(TILE * TILE)});
					const index = (c.z - tz * TILE) * TILE + (c.x - tx * TILE);
					const existing = tile.kind[index], height = tile.height[index];
					let ok;
					if (existing === 0) ok = true;
					else if (tile.owner[index] === owner) ok = kind > existing;
					else if (c.y > height + 1.5) ok = true; // passing over a lower track
					else if (c.y < height - 1.5) ok = false;
					else ok = kind > existing; // junctions on the same level merge
					if (!ok) return;
					tile.kind[index] = kind;
					tile.height[index] = c.y;
					tile.owner[index] = owner;
					tile.maxY = Math.max(tile.maxY, c.y);
				};
				for (const c of ring.values()) write(c, OUTLINE);
				for (const c of core.values()) write(c, CORE);
			}

			for (const tile of tiles.values()) {
				// Own mipmaps for zooming out: each pixel is the brightest of the four below it, so tracks stay
				// white lines instead of averaging away into their border and the empty space around them. Nearest
				// filtering, blending would grey them again.
				const levels = [];
				let kinds = tile.kind, size = TILE;
				for (;;) {
					levels.push(trackCanvas(kinds, size, CORE));
					if (size === 1) break;
					const half = size / 2, next = new Uint8Array(half * half);
					for (let z = 0; z < half; z++) for (let x = 0; x < half; x++) {
						const i = z * 2 * size + x * 2;
						next[z * half + x] = Math.max(kinds[i], kinds[i + 1], kinds[i + size], kinds[i + size + 1]);
					}
					kinds = next;
					size = half;
				}
				const texture = new THREE.CanvasTexture(levels[0]);
				texture.mipmaps = levels;
				texture.generateMipmaps = false;
				texture.magFilter = THREE.NearestFilter;
				texture.minFilter = THREE.NearestMipmapNearestFilter;
				const mesh = new THREE.Mesh(this.plane(0, 0, 1, 1, 1, 1),
					new THREE.MeshBasicMaterial({map: texture, transparent: true, depthTest: false, depthWrite: false}));
				mesh.scale.set(TILE, 1, TILE);
				mesh.position.set(tile.tx * TILE + TILE / 2, tile.maxY + 1, tile.tz * TILE + TILE / 2);
				mesh.renderOrder = 10;
				mesh.userData.owned = true;
				this.flatTracks.add(noPick(mesh));
			}
		}

		// White bars with black borders along the track, tilted with banked curves, in meshes per area. The border is
		// a lower black rim beside the white top plus black sides, never under the white top: two surfaces that close
		// can't be told apart by the depth buffer from afar, which showed as black spots.
		buildSolidTracks(paths, width, height) {
			const THREE = this.THREE;
			const builders = new Map();
			const w = width / 2, outer = w + width * TRACK_BORDER, rim = height * BORDER_HEIGHT;
			for (const path of paths) {
				const pts = path.points, normals = path.normals, n = pts.length / 3;
				const cx = Math.floor(pts[0] / CHUNK), cz = Math.floor(pts[2] / CHUNK), k = cx + "," + cz;
				let b = builders.get(k);
				if (!b) builders.set(k, b = {origin: [cx * CHUNK, Math.round(pts[1]), cz * CHUNK],
					white: {positions: [], indices: []}, black: {positions: [], indices: []}});
				const quad = (part, corners) => {
					const base = part.positions.length / 3;
					for (const p of corners) part.positions.push(p[0] - b.origin[0], p[1] - b.origin[1], p[2] - b.origin[2]);
					// Counter-clockwise seen from outside, so they aren't culled
					part.indices.push(base, base + 2, base + 1, base, base + 3, base + 2);
				};
				const frames = [];
				for (let i = 0; i < n; i++) {
					const a = Math.max(0, i - 1), c = Math.min(n - 1, i + 1);
					const t = normalize([pts[c * 3] - pts[a * 3], pts[c * 3 + 1] - pts[a * 3 + 1], pts[c * 3 + 2] - pts[a * 3 + 2]]);
					let u = normals ? normalize([normals[i * 3], normals[i * 3 + 1], normals[i * 3 + 2]]) : [0, 1, 0];
					const s = normalize(cross(t, u));
					u = normalize(cross(s, t));
					frames.push({p: [pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2]], s, u});
				}
				const at = (f, across, up) => [0, 1, 2].map(j => f.p[j] + f.s[j] * across + f.u[j] * up);
				// Faces between two frames: a top from across a to b at height y, a side at across x from y0 to y1
				const top = (part, f0, f1, a, b2, y) => quad(part, [at(f0, a, y), at(f1, a, y), at(f1, b2, y), at(f0, b2, y)]);
				const side = (f0, f1, x, y0, y1) => quad(b.black, x > 0
					? [at(f0, x, y0), at(f0, x, y1), at(f1, x, y1), at(f1, x, y0)]
					: [at(f1, x, y0), at(f1, x, y1), at(f0, x, y1), at(f0, x, y0)]);
				for (let i = 0; i < n - 1; i++) {
					const f0 = frames[i], f1 = frames[i + 1];
					top(b.white, f0, f1, -w, w, height);
					top(b.black, f0, f1, w, outer, rim);
					top(b.black, f0, f1, -outer, -w, rim);
					for (const x of [w, -w]) side(f0, f1, x, rim, height);
					for (const x of [outer, -outer]) side(f0, f1, x, 0, rim);
				}
				// Ends of a run: the bar's and the rims' profiles
				const first = frames[0], last = frames[n - 1];
				for (const [x, y0, y1] of [[w, rim, height], [outer, 0, rim]]) {
					quad(b.black, [at(first, -x, y0), at(first, -x, y1), at(first, x, y1), at(first, x, y0)]);
					quad(b.black, [at(last, x, y0), at(last, x, y1), at(last, -x, y1), at(last, -x, y0)]);
				}
			}
			for (const b of builders.values()) {
				for (const [part, material] of [[b.white, this.trackWhite], [b.black, this.trackBlack]]) {
					const geometry = new THREE.BufferGeometry();
					geometry.setAttribute("position", new THREE.Float32BufferAttribute(part.positions, 3));
					geometry.setIndex(part.positions.length / 3 > 65535 ? new THREE.Uint32BufferAttribute(part.indices, 1) : new THREE.Uint16BufferAttribute(part.indices, 1));
					geometry.computeBoundingSphere();
					const mesh = new THREE.Mesh(geometry, material);
					mesh.position.set(...b.origin);
					this.solidTracks.add(noPick(mesh));
				}
			}
		}

		// ---------------------------------------------------------------------------------------------------
		// Trains
		// ---------------------------------------------------------------------------------------------------

		updateTrains(list) {
			const now = performance.now();
			const seen = new Set();
			for (const data of list) {
				seen.add(data.id);
				let train = this.state.get(data.id);
				if (!train) this.state.set(data.id, train = {data, from: null, to: null, start: now, flat: [], solid: [], models: []});
				const target = data.carriages.map(c => c.anchors);
				const current = train.to ? this.anchorsAt(train, now) : target;
				train.from = current.length === target.length ? current : target;
				train.to = target;
				train.start = now;
				train.data = data;
			}
			for (const id of [...this.state.keys()]) if (!seen.has(id)) this.removeTrain(id);
		}

		removeTrain(id) {
			const train = this.state.get(id);
			if (!train) return;
			for (const mesh of train.flat) this.flatTrains.remove(mesh);
			for (const object of train.solid) this.solidTrains.remove(object);
			for (const slot of train.models) this.dropModel(slot);
			train.models = [];
			this.state.delete(id);
		}

		// Anchors moving from the previous update to the newest over one update interval
		anchorsAt(train, now) {
			const k = Math.min(1, (now - train.start) / this.interval);
			return train.to.map((to, i) => {
				const from = train.from[i] || to;
				return to.map((v, j) => from[j] + (v - from[j]) * k);
			});
		}

		onFrame() {
			const style = this.style;
			if (!style) return;
			const flat = this.app.appState.controls.state === "flat";
			this.flatTracks.visible = this.flatTrains.visible = flat && style.flat;
			this.solidTracks.visible = this.solidTrains.visible = !flat && style.view3d;
			// BlueMap draws hi-res tiles in a square around loadedCenter, and none while zoomed out that far
			const data = this.viewer.data, zoomedIn = this.viewer.controlsManager && this.viewer.controlsManager.distance < 1000;
			if (data && data.loadedCenter) this.hires.value.set(data.loadedCenter.x, data.loadedCenter.y,
				zoomedIn ? (data.loadedHiresViewDistance || 0) - HIRES_TILE : -1);
			this.placeStations(flat ? style.flat : style.view3d, flat);
			if (this.state.size === 0) return;
			const now = performance.now();
			let moving = false;
			for (const train of this.state.values()) {
				const anchors = this.anchorsAt(train, now);
				if (now - train.start < this.interval || train.data.derailed) moving = true;
				this.placeFlat(train, anchors, now, flat && style.flat);
				this.placeSolid(train, anchors, !flat && style.view3d);
			}
			if (moving) this.viewer.redraw();
		}

		// Create's sprites, placed the way its train map does it (TrainMapManager): per carriage a row of 16x16
		// segments stepping along one of 8 directions, one sprite pixel per block
		placeFlat(train, anchors, now, show) {
			const data = train.data, colour = data.colour;
			let used = 0;
			const sprite = (u, v, w, h, x, y, z, order, material, sheet) => {
				let mesh = train.flat[used];
				if (!mesh) {
					mesh = noPick(new this.THREE.Mesh(this.plane(0, 0, 1, 1, 1, 1), material));
					train.flat[used] = mesh;
					this.flatTrains.add(mesh);
				}
				const size = sheet.image ? [sheet.image.width, sheet.image.height] : sheet.userData.size;
				mesh.geometry = this.plane(u, v, w, h, size[0], size[1]);
				mesh.material = material;
				mesh.scale.set(w, 1, h);
				mesh.position.set(x + w / 2, y, z + h / 2);
				mesh.renderOrder = order;
				mesh.visible = true;
				used++;
			};
			if (show) {
				anchors.forEach((a, i) => {
					const cx = (a[0] + a[3]) / 2, cy = (a[1] + a[4]) / 2 + 4, cz = (a[2] + a[5]) / 2;
					let rotation = mod(Math.floor(0.5 + Math.atan2(a[3] - a[0], a[5] - a[2]) * 57.2958 / 22.5), 8);
					if (data.derailed) rotation = mod((Math.floor(now / 50 / 8) + i * 3) * (i % 2 === 0 ? 1 : -1), 8);
					const spacing = (data.carriages[i].spacing || 0) + 1;
					let length = 2;
					if (rotation % 4 === 0) length += Math.floor((spacing - 2) / 3 + 0.5);
					else if (rotation % 4 === 2) length += Math.floor((spacing - (5 - 2 * Math.SQRT2)) / (2 * Math.SQRT2) + 0.5);
					else length += Math.floor((spacing - (5 - Math.sqrt(5))) / Math.sqrt(5) + 0.5);
					length = Math.max(2, length);
					const left = cx - (7.5 + (length - 3) * STEP_X[rotation] / 2);
					const top = cz - (6.5 + (length - 3) * STEP_Z[rotation] / 2);
					for (let k = 0; k < length; k++) {
						const type = k === 0 ? 1 : k === length - 1 ? 2 : 3;
						const step = k === 0 ? 0 : k === length - 1 ? k - 2 : k - 1;
						sprite(rotation * SPRITE + (colour % 4) * 128, type * SPRITE + Math.floor(colour / 4) * 64, SPRITE, SPRITE,
							left + step * STEP_X[rotation], cy, top + step * STEP_Z[rotation] - 3, 20 + i * 0.01 + k * 0.0001,
							this.spriteMaterial, this.sheet);
					}
				});
				if (data.signal && anchors.length > 0) {
					const head = data.backwards ? anchors[anchors.length - 1].slice(3) : anchors[0];
					sprite(SIGNAL.u, SIGNAL.v, SIGNAL.w, SIGNAL.h, head[0] - 0.5, head[1] + 4, head[2] - 3.5, 30, this.signalMaterial, this.widgets);
				}
			}
			for (let i = used; i < train.flat.length; i++) train.flat[i].visible = false;
		}

		// ---------------------------------------------------------------------------------------------------
		// Stations
		// ---------------------------------------------------------------------------------------------------

		updateStations(list) {
			const key = JSON.stringify(list);
			if (key === this.stationKey) return;
			this.stationKey = key;
			this.clear(this.stations, false);
			for (const station of list) {
				const mesh = noPick(new this.THREE.Mesh(this.plane(0, 0, 1, 1, 1, 1), this.flatStationMaterial));
				mesh.userData.station = station;
				// Create's hover highlight: a white outline drawn over the arrow, shown on the hovered station
				const highlight = noPick(new this.THREE.Mesh(this.plane(0, 0, 1, 1, 1, 1), this.flatStationMaterial));
				mesh.userData.highlight = highlight;
				this.stations.add(mesh, highlight);
			}
		}

		// Create's arrows as its map draws them (TrainMapManager.drawPoints): 5x5 blocks around the station's block,
		// the straight or the diagonal arrow, turned clockwise a quarter per two rotations, with a white outline over
		// it when hovered. Flat on the ground, so they keep their direction and size when the 3D view turns or zooms.
		placeStations(show, flat) {
			const height = flat ? 2 : (this.style.trackHeight || 0) + 0.03;
			const size = this.widgets.image ? [this.widgets.image.width, this.widgets.image.height] : this.widgets.userData.size;
			const place = (mesh, sprite, station, lift, order) => {
				const [x, y, z] = station.pos;
				mesh.geometry = this.plane(sprite.u, sprite.v, sprite.size, sprite.size, size[0], size[1]);
				mesh.material = flat ? this.flatStationMaterial : this.solidStationMaterial;
				mesh.scale.set(sprite.size, 1, sprite.size);
				mesh.rotation.y = -Math.floor(station.rotation / 2) * Math.PI / 2;
				mesh.position.set(Math.floor(x) + 0.5, y + height + lift, Math.floor(z) + 0.5);
				mesh.renderOrder = order;
			};
			for (const mesh of this.stations.children) {
				const station = mesh.userData.station;
				if (!station) continue;
				const highlight = mesh.userData.highlight;
				mesh.visible = show;
				highlight.visible = show && station.id === this.hovered;
				if (!show) continue;
				place(mesh, STATION[station.rotation % 2], station, 0, 15);
				if (highlight.visible) place(highlight, STATION_HIGHLIGHT[station.rotation % 2], station, 0.01, 16);
			}
		}

		// Beyond BlueMap's hi-res area the terrain is its low-res heightmap, which counts track blocks as full blocks
		// and gets coarser further out, so things lying on the track would sink into it. There they are drawn as if a
		// little closer to the camera: only their depth changes, not where they show on screen.
		pulled(material) {
			material.onBeforeCompile = shader => {
				shader.uniforms.dtHires = this.hires;
				shader.vertexShader = "uniform vec3 dtHires;\n" + shader.vertexShader.replace("#include <project_vertex>", [
					"vec4 mvPosition = modelViewMatrix * vec4(transformed, 1.0);",
					"vec2 dtOffset = abs((modelMatrix * vec4(transformed, 1.0)).xz - dtHires.xy);",
					"if (max(dtOffset.x, dtOffset.y) > dtHires.z) {",
					"\tfloat dtDistance = length(mvPosition.xyz);",
					`\tmvPosition.xyz *= max(0.0, 1.0 - (${PULL_BLOCKS.toFixed(3)} + ${PULL_SHARE.toFixed(4)} * dtDistance) / dtDistance);`,
					"}",
					"gl_Position = projectionMatrix * mvPosition;"].join("\n"));
			};
			return material;
		}

		// ---------------------------------------------------------------------------------------------------
		// Carriage boxes
		// ---------------------------------------------------------------------------------------------------

		// Boxes like the mod's unseen carriages in game: from the carriage's measured bounds, or reaching halfway to
		// the neighbouring carriages
		placeSolid(train, anchors, show) {
			const THREE = this.THREE, data = train.data;
			while (train.solid.length > anchors.length * 2) this.solidTrains.remove(train.solid.pop());
			while (train.models.length > anchors.length) this.dropModel(train.models.pop());
			const head = data.backwards ? anchors.length - 1 : 0;
			anchors.forEach((a, i) => {
				let body = train.solid[i * 2], edges = train.solid[i * 2 + 1];
				const headEnd = i !== head ? 0 : data.backwards ? 2 : 1;
				const key = data.colour + "|" + headEnd;
				if (!body || body.userData.key !== key) {
					if (body) this.solidTrains.remove(body, edges);
					body = noPick(new THREE.Mesh(this.unitBox, this.boxMaterials(data.colour, headEnd)));
					edges = noPick(new THREE.LineSegments(this.unitEdges, this.material("line" + data.colour,
						() => new THREE.LineBasicMaterial({color: this.style.outlines[data.colour]}))));
					body.userData.key = key;
					body.matrixAutoUpdate = edges.matrixAutoUpdate = false;
					train.solid[i * 2] = body;
					train.solid[i * 2 + 1] = edges;
					this.solidTrains.add(body, edges);
				}
				const model = this.carriageModel(train, i, data.carriages[i].model);
				body.visible = edges.visible = show;
				if (model) model.visible = false;
				if (!show) return;

				let f = [a[0] - a[3], a[1] - a[4], a[2] - a[5]];
				const span = Math.hypot(...f);
				f = span > 1e-3 ? f.map(v => v / span) : [1, 0, 0];
				// Up tilts with the track on slopes, right is across it
				const u = normalize([-f[0] * f[1], 1 - f[1] * f[1], -f[2] * f[1]]);
				const r = cross(f, u);
				const mid = [(a[0] + a[3]) / 2, (a[1] + a[4]) / 2, (a[2] + a[5]) / 2];
				// Its real blocks where BlueMap draws hi-res tiles: modelled in the box's frame, x along, y up, z right
				const hires = this.hires.value;
				if (model && hires.z >= 0 && Math.max(Math.abs(mid[0] - hires.x), Math.abs(mid[2] - hires.y)) <= hires.z) {
					model.matrix.set(
						f[0], u[0], r[0], mid[0],
						f[1], u[1], r[1], mid[1],
						f[2], u[2], r[2], mid[2],
						0, 0, 0, 1);
					model.matrixWorldNeedsUpdate = true;
					model.visible = true;
					body.visible = edges.visible = false;
					return;
				}
				let bounds = data.carriages[i].bounds;
				// Measured: half a block off each end, so a gap shows between carriages like on the real train
				// (the blocks bridging that gap count as part of the carriages)
				if (bounds) bounds = [bounds[0] + END_GAP, bounds[1] - END_GAP, bounds[2], bounds[3], bounds[4], bounds[5]];
				else {
					let front = i > 0 ? overhang(a, anchors[i - 1], 3) : NaN;
					let back = i < anchors.length - 1 ? overhang(a.slice(3), anchors[i + 1], 0) : NaN;
					if (isNaN(front)) front = isNaN(back) ? DEFAULT_OVERHANG : back;
					if (isNaN(back)) back = front;
					bounds = [-span / 2 - back, span / 2 + front, -BOX_WIDTH / 2, BOX_WIDTH / 2, 0, BOX_HEIGHT];
				}
				const corner = [0, 1, 2].map(j => mid[j] + f[j] * bounds[0] + u[j] * bounds[4] + r[j] * bounds[2]);
				const l = bounds[1] - bounds[0], h = bounds[5] - bounds[4], w = bounds[3] - bounds[2];
				// Unit box: x along the carriage, y up, z to its right
				body.matrix.set(
					f[0] * l, u[0] * h, r[0] * w, corner[0],
					f[1] * l, u[1] * h, r[1] * w, corner[1],
					f[2] * l, u[2] * h, r[2] * w, corner[2],
					0, 0, 0, 1);
				edges.matrix.copy(body.matrix);
				body.matrixWorldNeedsUpdate = edges.matrixWorldNeedsUpdate = true;
			});
		}

		// A carriage's full-detail model once loaded, else null. version: from live.json, 0/undefined for none.
		carriageModel(train, i, version) {
			let slot = train.models[i];
			if (slot && slot.version !== version) {
				this.dropModel(slot);
				slot = train.models[i] = undefined;
			}
			if (!version) return null;
			if (!slot) {
				slot = train.models[i] = {version, model: null};
				fetch(`${BASE}models/${encodeURIComponent(train.data.id)}-${i}.dtm?v=${version}`)
					.then(response => {
						if (!response.ok) throw new Error(`HTTP ${response.status}`);
						return response.arrayBuffer();
					})
					.then(inflate)
					.then(async buffer => {
						const data = parseModel(buffer);
						const image = await createImageBitmap(new Blob([data.png], {type: "image/png"}),
							{premultiplyAlpha: "none", colorSpaceConversion: "none"});
						// Dropped (train gone, other map, newer version) while loading
						if (train.models[i] !== slot) {
							image.close();
							return;
						}
						slot.model = noPick(this.buildModel(data, image));
						slot.model.matrixAutoUpdate = false;
						slot.model.visible = false;
						this.solidTrains.add(slot.model);
						this.viewer.redraw();
					})
					.catch(() => {
						// Stays a box
					});
			}
			return slot.model;
		}

		// One mesh per group of the model (opaque, translucent), quads as two triangles each
		buildModel(data, image) {
			const THREE = this.THREE;
			const texture = new THREE.Texture(image);
			texture.flipY = false;
			texture.magFilter = texture.minFilter = THREE.NearestFilter;
			texture.generateMipmaps = false;
			texture.needsUpdate = true;
			const model = new THREE.Group();
			model.userData.texture = texture;
			for (const group of data.groups) {
				const vertices = group.light.length, indices = new (vertices > 65535 ? Uint32Array : Uint16Array)(vertices / 4 * 6);
				for (let q = 0, v = 0; v < vertices; q += 6, v += 4) indices.set([v, v + 1, v + 2, v, v + 2, v + 3], q);
				const geometry = new THREE.BufferGeometry();
				geometry.setAttribute("position", new THREE.BufferAttribute(group.positions, 3));
				geometry.setAttribute("uv", new THREE.BufferAttribute(group.uvs, 2));
				geometry.setAttribute("color", new THREE.BufferAttribute(group.colours, 4, true));
				geometry.setAttribute("dtLight", new THREE.BufferAttribute(group.light, 1));
				geometry.setIndex(new THREE.BufferAttribute(indices, 1));
				geometry.computeBoundingSphere();
				model.add(noPick(new THREE.Mesh(geometry, this.modelMaterial(texture, group.translucent))));
			}
			return model;
		}

		// The model's texture and colours, lit like BlueMap's hi-res tiles: full sunlight scaled by its day/night
		// setting, block light (lamps) staying, never darker than its ambient light. Both sides, as entity parts can be
		// open shapes.
		modelMaterial(texture, translucent) {
			const THREE = this.THREE;
			const material = new THREE.MeshBasicMaterial({map: texture, vertexColors: true, side: THREE.DoubleSide,
				transparent: translucent, depthWrite: !translucent, alphaTest: translucent ? 0.01 : 0.1});
			const uniforms = this.viewer.uniforms || (this.viewer.data && this.viewer.data.uniforms) || {};
			material.onBeforeCompile = shader => {
				shader.uniforms.dtSunlight = uniforms.sunlightStrength || {value: 1};
				shader.uniforms.dtAmbient = uniforms.ambientLight || {value: 0};
				shader.vertexShader = "attribute float dtLight;\nvarying float vDtLight;\n" + shader.vertexShader
					.replace("#include <begin_vertex>", "#include <begin_vertex>\n\tvDtLight = dtLight;");
				shader.fragmentShader = "uniform float dtSunlight;\nuniform float dtAmbient;\nvarying float vDtLight;\n" + shader.fragmentShader
					.replace("#include <color_fragment>", "#include <color_fragment>\n\tdiffuseColor.rgb *= mix(dtAmbient, 1.0, mix(vDtLight, 15.0, dtSunlight) / 15.0);");
			};
			return material;
		}

		dropModel(slot) {
			if (!slot || !slot.model) return;
			this.solidTrains.remove(slot.model);
			for (const mesh of slot.model.children) {
				mesh.geometry.dispose();
				mesh.material.dispose();
			}
			slot.model.userData.texture.dispose();
		}

		// BoxGeometry faces: +x front, -x back, +y roof, -y bottom, +z right, -z left. Like the map sprites: white
		// roof and white front of the train, walls in its colour, ends and bottom darker so the shape reads in 3D.
		// headEnd: 1 front, 2 back, 0 none.
		boxMaterials(colour, headEnd) {
			const THREE = this.THREE;
			const shade = (s) => this.material(colour + "|" + s, () => new THREE.MeshBasicMaterial({
				color: new THREE.Color(this.style.walls[colour]).multiplyScalar(s)}));
			const white = this.material("white", () => new THREE.MeshBasicMaterial({color: 0xffffff}));
			return [headEnd === 1 ? white : shade(0.8), headEnd === 2 ? white : shade(0.8), white, shade(0.6), shade(1), shade(1)];
		}

		material(key, create) {
			let material = this.materials.get(key);
			if (!material) this.materials.set(key, material = create());
			return material;
		}

		// A flat square in the XZ plane (north up) showing a part of a texture, cached per part
		plane(u, v, w, h, width, height) {
			const key = [u, v, w, h, width, height].join();
			let geometry = this.uvPlanes.get(key);
			if (!geometry) {
				geometry = new this.THREE.PlaneGeometry(1, 1).rotateX(-Math.PI / 2);
				const u0 = u / width, u1 = (u + w) / width, v0 = 1 - v / height, v1 = 1 - (v + h) / height;
				geometry.setAttribute("uv", new this.THREE.Float32BufferAttribute([u0, v0, u1, v0, u0, v1, u1, v1], 2));
				this.uvPlanes.set(key, geometry);
			}
			return geometry;
		}

		// ---------------------------------------------------------------------------------------------------
		// Hover box: what Create's map tells about the train or station under the mouse
		// ---------------------------------------------------------------------------------------------------

		hover(event) {
			const root = this.viewer.rootElement, style = this.style;
			const flat = this.app.appState.controls.state === "flat";
			let best = null;
			if (root && style && root.contains(event.target) && (flat ? style.flat : style.view3d)) {
				const rect = root.getBoundingClientRect(), camera = this.viewer.camera, now = performance.now();
				const mouse = [event.clientX - rect.left, event.clientY - rect.top];
				const toScreen = (x, y, z) => {
					const v = new this.THREE.Vector3(x, y, z).project(camera);
					return v.z < -1 || v.z > 1 ? null : [(v.x + 1) / 2 * rect.width, (1 - v.y) / 2 * rect.height];
				};
				// How far past its reach the mouse is: carriages along the line between their anchors, stations
				// around their arrow; the nearest wins
				let bestDistance = 0;
				const consider = (distance, what) => {
					if (distance <= bestDistance) {
						best = what;
						bestDistance = distance;
					}
				};
				if (shown(this.trains)) {
					for (const train of this.state.values()) {
						if (!train.data.info) continue;
						for (const a of this.anchorsAt(train, now)) {
							const lift = flat ? 0 : BOX_HEIGHT / 2;
							const p = toScreen(a[0], a[1] + lift, a[2]), q = toScreen(a[3], a[4] + lift, a[5]);
							if (!p || !q) continue;
							const span = Math.hypot(a[0] - a[3], a[1] - a[4], a[2] - a[5]);
							const perBlock = span > 1 ? Math.hypot(p[0] - q[0], p[1] - q[1]) / span : 0;
							consider(segmentDistance(mouse, p, q) - Math.max(8, perBlock * 3), {lines: train.data.info});
						}
					}
				}
				if (shown(this.stations)) {
					for (const mesh of this.stations.children) {
						const station = mesh.userData.station, c = mesh.position;
						if (!station) continue;
						const p = toScreen(c.x, c.y, c.z), px = toScreen(c.x + 1, c.y, c.z), pz = toScreen(c.x, c.y, c.z + 1);
						if (!p || !px || !pz) continue;
						const perBlock = Math.max(Math.hypot(px[0] - p[0], px[1] - p[1]), Math.hypot(pz[0] - p[0], pz[1] - p[1]));
						consider(Math.hypot(mouse[0] - p[0], mouse[1] - p[1]) - Math.max(8, perBlock * 3),
							{lines: [[station.name, "name"]], station: station.id});
					}
				}
			}

			const hovered = best && best.station ? best.station : null;
			if (hovered !== this.hovered) {
				this.hovered = hovered;
				this.viewer.redraw();
			}
			if (!best) {
				this.tooltip.style.display = "none";
				return;
			}
			const container = document.getElementById("map-container") || root;
			if (this.tooltip.parentNode !== container) container.appendChild(this.tooltip);
			const text = JSON.stringify(best.lines);
			if (this.tooltip.dataset.text !== text) {
				this.tooltip.dataset.text = text;
				// Like BlueMap's marker popups: the name in bold above a line, details below, problems in orange
				const children = [];
				for (const [line, role] of best.lines) {
					const element = document.createElement(role === "name" ? "b" : "div");
					element.textContent = line;
					if (role === "warning") element.style.color = "#ffae60";
					children.push(element);
					if (role === "name" && best.lines.length > 1) children.push(document.createElement("hr"));
				}
				this.tooltip.replaceChildren(...children);
			}
			const area = container.getBoundingClientRect();
			this.tooltip.style.left = (event.clientX - area.left) + "px";
			this.tooltip.style.top = (event.clientY - area.top - 6) + "px";
			this.tooltip.style.display = "block";
		}

		// ---------------------------------------------------------------------------------------------------

		// Our layers live in the server's marker sets, so the marker menu switches them. BlueMap rebuilds its marker
		// tree on reloads, so this keeps checking.
		attach() {
			const root = this.viewer.markers;
			if (!root) return;
			for (const [group, id] of [[this.tracks, TRACK_SET], [this.trains, TRAIN_SET], [this.stations, STATION_SET]]) {
				const parent = root.markerSets.get(id) || root;
				if (group.parent !== parent) {
					if (group.parent) group.parent.remove(group);
					parent.add(group);
					this.viewer.redraw();
				}
			}
		}

		clear(group, dispose) {
			for (const child of [...group.children]) {
				group.remove(child);
				if (dispose && child.userData.owned) {
					child.material.map.dispose();
					child.material.dispose();
				}
				if (dispose && child.geometry && !child.userData.owned) child.geometry.dispose();
			}
		}
	}

	// One mipmap level of a track tile: core white, border black
	function trackCanvas(kinds, size, core) {
		const canvas = document.createElement("canvas");
		canvas.width = canvas.height = size;
		const context = canvas.getContext("2d");
		const image = context.createImageData(size, size);
		for (let i = 0; i < kinds.length; i++) {
			if (kinds[i] === 0) continue;
			const v = kinds[i] === core ? 255 : 0;
			image.data[i * 4] = image.data[i * 4 + 1] = image.data[i * 4 + 2] = v;
			image.data[i * 4 + 3] = 255;
		}
		context.putImageData(image, 0, 0);
		return canvas;
	}

	// The mod gzips models; a web server may have unpacked them already on the way
	async function inflate(buffer) {
		const head = new Uint8Array(buffer, 0, 2);
		if (head[0] !== 0x1f || head[1] !== 0x8b) return buffer;
		return new Response(new Blob([buffer]).stream().pipeThrough(new DecompressionStream("gzip"))).arrayBuffer();
	}

	// CarriageModelFormat: header, PNG sheet, then per group positions, uvs, colours and block light
	function parseModel(buffer) {
		const view = new DataView(buffer);
		if (String.fromCharCode(...new Uint8Array(buffer, 0, 4)) !== "DTM1") throw new Error("not a carriage model");
		const pngLength = view.getUint32(8, true);
		const png = new Uint8Array(buffer, 12, pngLength);
		let at = 12 + ((pngLength + 3) & ~3);
		const count = view.getUint32(at, true);
		at += 4;
		const heads = [];
		for (let i = 0; i < count; i++, at += 8) heads.push({flags: view.getUint32(at, true), quads: view.getUint32(at + 4, true)});
		const groups = heads.map(head => {
			const n = head.quads * 4;
			const group = {translucent: (head.flags & 1) !== 0};
			group.positions = new Float32Array(buffer, at, n * 3);
			at += n * 12;
			group.uvs = new Float32Array(buffer, at, n * 2);
			at += n * 8;
			group.colours = new Uint8Array(buffer, at, n * 4);
			at += n * 4;
			group.light = new Uint8Array(buffer, at, n);
			at += n;
			return group;
		});
		return {png, groups};
	}

	function noPick(object) {
		object.raycast = () => {};
		return object;
	}

	// Whether an object and all its parents are visible (the marker menu hides whole marker sets)
	function shown(object) {
		for (let o = object; o; o = o.parent) if (!o.visible) return false;
		return !!object.parent;
	}

	// Screen distance from point m to the segment p-q
	function segmentDistance(m, p, q) {
		const dx = q[0] - p[0], dy = q[1] - p[1], l = dx * dx + dy * dy;
		const t = l === 0 ? 0 : Math.max(0, Math.min(1, ((m[0] - p[0]) * dx + (m[1] - p[1]) * dy) / l));
		return Math.hypot(m[0] - p[0] - t * dx, m[1] - p[1] - t * dy);
	}

	function mod(a, n) {
		return ((a % n) + n) % n;
	}

	function normalize(v) {
		const l = Math.hypot(v[0], v[1], v[2]) || 1;
		return [v[0] / l, v[1] / l, v[2] / l];
	}

	function cross(a, b) {
		return [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
	}

	// From an anchor (xyz at `a`) to the middle of the gap to the neighbouring carriage's anchor (xyz at its offset)
	function overhang(a, neighbour, offset) {
		const d = Math.hypot(neighbour[offset] - a[0], neighbour[offset + 1] - a[1], neighbour[offset + 2] - a[2]);
		return Math.min(MAX_OVERHANG, Math.max(0.5, (d - COUPLING_GAP) / 2));
	}

	function boot(attempt = 0) {
		const app = window.bluemap;
		if (app && app.mapViewer && app.mapViewer.markers && window.BlueMap && window.BlueMap.Three) {
			window.distantTrains = new TrainMap(app);
			return;
		}
		if (attempt < 240) setTimeout(() => boot(attempt + 1), 250);
		else console.warn("[BlueMap Create Track Overlay] BlueMap web app not found, train map disabled.");
	}

	boot();
})();
