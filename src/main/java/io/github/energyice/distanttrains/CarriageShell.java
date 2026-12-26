package io.github.energyice.distanttrains;

import java.util.ArrayList;
import java.util.List;

//The outside of a carriage, for its lower detail levels. Every block shape (copycat panels, steps, Framed Blocks,
// closed doors) goes into a grid of 1/8 block voxels in carriage frame coordinates; a flood fill from outside finds
// what can be seen. From that:
//  L1: the outer surface, one colour per block, flat areas merged into large quads
//  L2: a few boxes along the carriage following its rough outline, textured with pictures of the outer surface
//  L3: the exact outer bounds with an average colour per side
//Pure array work without game calls, so it runs on a background thread.
final class CarriageShell {
    static final int RES = 8;
    //Box corners: bit 0 front (+along), bit 1 right (+across), bit 2 top. Faces as corner quadruples, counter-clockwise
    // seen from outside: top, bottom, left, right, front, back. Shared with DistantTrainRenderer.
    static final int[][] FACES = {{4, 6, 7, 5}, {0, 1, 3, 2}, {0, 4, 5, 1}, {2, 3, 7, 6}, {1, 5, 7, 3}, {0, 2, 6, 4}};
    //Frame axes: 0 along (towards the leading end), 1 across (to the right), 2 up
    //Face directions in FACES order: top, bottom, left, right, front, back
    private static final int[] FACE_AXIS = {2, 2, 1, 1, 0, 0};
    private static final int[] FACE_SIGN = {1, -1, -1, 1, 1, -1};
    private static final float[] SHADES = {1, 0.5f, 0.8f, 0.8f, 0.65f, 0.65f};
    //L2 follows the outline in steps of half a block
    private static final int L2_STEP = RES / 2;
    //Larger carriages than this many voxels (~16 M, 4 bytes each) aren't worth the memory, they keep L0 and boxes
    private static final long MAX_VOXELS = 1L << 24;
    private static final double EPSILON = 1e-4;

    //boxes: 6 floats per box in frame blocks from the carriage origin: along0, along1, across0, across1, up0, up1
    //light: the block light it glows with to the outside, 0-15
    record Part(float[] boxes, int rgb, int light) {}

    //l1: 12 floats per quad (4 corners x along, across, up), l1Colours: rgb per quad.
    //l2: 20 floats per quad (4 corners x along, across, up, u, v), textured with image (ABGR pixels, imageWidth wide).
    //bounds: along0, along1, across0, across1, up0, up1. faceColours: rgb per face, FACES order.
    record Data(float[] l1, int[] l1Colours, float[] l2, int[] image, int imageWidth, int imageHeight,
                float[] bounds, int[] faceColours, int[] glow, int[] glowColours) {}

    private final int[] origin = new int[3], size = new int[3];
    private final int[] owner;
    private final boolean[] outside;
    private final int[] colours;

    private CarriageShell(List<Part> parts) {
        int[] min = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE}, max = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (Part part : parts) {
            for (int b = 0; b < part.boxes().length; b += 6) {
                for (int axis = 0; axis < 3; axis++) {
                    int[] range = voxels(part.boxes()[b + axis * 2], part.boxes()[b + axis * 2 + 1]);
                    min[axis] = Math.min(min[axis], range[0]);
                    max[axis] = Math.max(max[axis], range[1]);
                }
            }
        }
        //One empty block around everything, so the flood fill can get all the way round
        for (int axis = 0; axis < 3; axis++) {
            origin[axis] = min[axis] - RES;
            size[axis] = max[axis] - min[axis] + 2 * RES;
        }
        owner = new int[size[0] * size[1] * size[2]];
        colours = new int[parts.size()];
        for (int p = 0; p < parts.size(); p++) {
            Part part = parts.get(p);
            colours[p] = part.rgb() & 0xFFFFFF | part.light() << 24;
            for (int b = 0; b < part.boxes().length; b += 6) {
                int[] a = voxels(part.boxes()[b], part.boxes()[b + 1]);
                int[] c = voxels(part.boxes()[b + 2], part.boxes()[b + 3]);
                int[] u = voxels(part.boxes()[b + 4], part.boxes()[b + 5]);
                for (int x = a[0]; x < a[1]; x++) for (int y = c[0]; y < c[1]; y++) for (int z = u[0]; z < u[1]; z++) {
                    owner[index(x - origin[0], y - origin[1], z - origin[2])] = p + 1;
                }
            }
        }
        outside = floodOutside();
    }

    static Data build(List<Part> parts) {
        if (parts.isEmpty()) return null;
        long voxels = 1;
        //Rough size check before allocating anything
        float[] extent = {Float.MAX_VALUE, -Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE};
        for (Part part : parts) {
            for (int b = 0; b < part.boxes().length; b += 6) {
                for (int i = 0; i < 6; i += 2) {
                    extent[i] = Math.min(extent[i], part.boxes()[b + i]);
                    extent[i + 1] = Math.max(extent[i + 1], part.boxes()[b + i + 1]);
                }
            }
        }
        for (int i = 0; i < 6; i += 2) voxels *= (long) ((extent[i + 1] - extent[i] + 3) * RES);
        if (voxels > MAX_VOXELS) return null;
        return new CarriageShell(parts).data();
    }

    //Voxels a frame range overlaps, at least one, so thin panels don't vanish
    private static int[] voxels(float from, float to) {
        int start = (int) Math.floor(from * RES + EPSILON), end = (int) Math.ceil(to * RES - EPSILON);
        return new int[]{start, Math.max(end, start + 1)};
    }

    private int index(int a, int c, int u) {
        return (a * size[1] + c) * size[2] + u;
    }

    private boolean inside(int a, int c, int u) {
        return a >= 0 && c >= 0 && u >= 0 && a < size[0] && c < size[1] && u < size[2];
    }

    //Every empty voxel connected to the grid's border. What stays unreached is the carriage's inside.
    private boolean[] floodOutside() {
        boolean[] reached = new boolean[owner.length];
        int[] queue = new int[owner.length];
        int head = 0, tail = 0;
        for (int a = 0; a < size[0]; a++) for (int c = 0; c < size[1]; c++) for (int u = 0; u < size[2]; u++) {
            boolean border = a == 0 || c == 0 || u == 0 || a == size[0] - 1 || c == size[1] - 1 || u == size[2] - 1;
            int i = index(a, c, u);
            if (border && owner[i] == 0) {
                reached[i] = true;
                queue[tail++] = i;
            }
        }
        int strideA = size[1] * size[2], strideC = size[2];
        while (head < tail) {
            int i = queue[head++];
            int a = i / strideA, c = (i / strideC) % size[1], u = i % size[2];
            for (int face = 0; face < 6; face++) {
                int na = a, nc = c, nu = u;
                switch (FACE_AXIS[face]) {
                    case 0 -> na += FACE_SIGN[face];
                    case 1 -> nc += FACE_SIGN[face];
                    default -> nu += FACE_SIGN[face];
                }
                if (!inside(na, nc, nu)) continue;
                int n = index(na, nc, nu);
                if (!reached[n] && owner[n] == 0) {
                    reached[n] = true;
                    queue[tail++] = n;
                }
            }
        }
        return reached;
    }

    private Data data() {
        //Tight bounds of everything solid, grid coordinates, end exclusive
        int[] low = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE}, high = {0, 0, 0};
        for (int a = 0; a < size[0]; a++) for (int c = 0; c < size[1]; c++) for (int u = 0; u < size[2]; u++) {
            if (owner[index(a, c, u)] == 0) continue;
            low[0] = Math.min(low[0], a);
            low[1] = Math.min(low[1], c);
            low[2] = Math.min(low[2], u);
            high[0] = Math.max(high[0], a + 1);
            high[1] = Math.max(high[1], c + 1);
            high[2] = Math.max(high[2], u + 1);
        }
        if (low[0] == Integer.MAX_VALUE) return null;

        List<float[]> l1 = new ArrayList<>();
        List<Integer> l1Colours = new ArrayList<>();
        for (int face = 0; face < 6; face++) surface(face, l1, l1Colours);

        Images images = new Images(low, high);
        float[] l2 = outline(low, high, images);

        float[] bounds = new float[6];
        for (int axis = 0; axis < 3; axis++) {
            bounds[axis * 2] = (float) (origin[axis] + low[axis]) / RES;
            bounds[axis * 2 + 1] = (float) (origin[axis] + high[axis]) / RES;
        }
        return new Data(flatten(l1, 12), l1Colours.stream().mapToInt(Integer::intValue).toArray(), l2,
                images.pixels, images.width, images.height, bounds, images.faceColours(images.pixels),
                images.glows ? images.glow : null, images.glows ? images.faceColours(images.glow) : null);
    }

    //The colour a voxel shows on a face, 0 if the voxel isn't on the outer surface there
    private int surfaceColour(int a, int c, int u, int face) {
        int o = owner[index(a, c, u)];
        if (o == 0) return 0;
        int na = a, nc = c, nu = u;
        switch (FACE_AXIS[face]) {
            case 0 -> na += FACE_SIGN[face];
            case 1 -> nc += FACE_SIGN[face];
            default -> nu += FACE_SIGN[face];
        }
        if (!inside(na, nc, nu) || !outside[index(na, nc, nu)]) return 0;
        //A marker bit, so black (0) still counts as a colour, and the light, so lit faces are merged on their own
        return shade(colours[o - 1], SHADES[face]) | colours[o - 1] & 0x0F000000 | 0x80000000;
    }

    //Greedy meshing: per layer of voxels facing one way, merge equal coloured faces into rectangles
    private void surface(int face, List<float[]> quads, List<Integer> quadColours) {
        int normal = FACE_AXIS[face];
        int uAxis = normal == 0 ? 1 : 0, vAxis = normal == 2 ? 1 : 2;
        int width = size[uAxis], height = size[vAxis];
        int[] mask = new int[width * height];
        int[] at = new int[3];
        for (int layer = 0; layer < size[normal]; layer++) {
            at[normal] = layer;
            for (int v = 0; v < height; v++) {
                for (int u = 0; u < width; u++) {
                    at[uAxis] = u;
                    at[vAxis] = v;
                    mask[v * width + u] = surfaceColour(at[0], at[1], at[2], face);
                }
            }
            for (int v = 0; v < height; v++) {
                for (int u = 0; u < width; ) {
                    int colour = mask[v * width + u];
                    if (colour == 0) {
                        u++;
                        continue;
                    }
                    int w = 1;
                    while (u + w < width && mask[v * width + u + w] == colour) w++;
                    int h = 1;
                    grow:
                    while (v + h < height) {
                        for (int k = 0; k < w; k++) if (mask[(v + h) * width + u + k] != colour) break grow;
                        h++;
                    }
                    for (int dv = 0; dv < h; dv++) for (int k = 0; k < w; k++) mask[(v + dv) * width + u + k] = 0;
                    float plane = (float) (origin[normal] + layer + (FACE_SIGN[face] > 0 ? 1 : 0)) / RES;
                    float u0 = (float) (origin[uAxis] + u) / RES, u1 = (float) (origin[uAxis] + u + w) / RES;
                    float v0 = (float) (origin[vAxis] + v) / RES, v1 = (float) (origin[vAxis] + v + h) / RES;
                    float[] quad = new float[12];
                    float[][] corners = {{u0, v0}, {u1, v0}, {u1, v1}, {u0, v1}};
                    for (int n = 0; n < 4; n++) {
                        quad[n * 3 + normal] = plane;
                        quad[n * 3 + uAxis] = corners[n][0];
                        quad[n * 3 + vAxis] = corners[n][1];
                    }
                    quads.add(quad);
                    quadColours.add(colour & 0x0FFFFFFF);
                    u += w;
                }
            }
        }
    }

    //Pictures of the outer surface seen from both sides, above and both ends, packed into one image:
    // right and left side (along x up), top (along x across), front and back end side by side (across x up)
    private final class Images {
        final int[] low, high;
        final int along, across, up, width, height;
        final int[] pixels;
        //The same pictures with only what glows
        final int[] glow;
        private boolean glows;
        //Pixel offsets of the pictures, FACES order (bottom has none)
        final int[][] offsets;

        Images(int[] low, int[] high) {
            this.low = low;
            this.high = high;
            along = high[0] - low[0];
            across = high[1] - low[1];
            up = high[2] - low[2];
            width = Math.max(along, 2 * across);
            height = 3 * up + across;
            pixels = new int[width * height];
            glow = new int[width * height];
            offsets = new int[][]{{0, 2 * up}, null, {0, up}, {0, 0}, {0, 2 * up + across}, {across, 2 * up + across}};
            for (int a = low[0]; a < high[0]; a++) {
                for (int u = low[2]; u < high[2]; u++) {
                    set(3, a - low[0], high[2] - 1 - u, firstSolid(a, u, 1, false, 3));
                    set(2, a - low[0], high[2] - 1 - u, firstSolid(a, u, 1, true, 2));
                }
                for (int c = low[1]; c < high[1]; c++) set(0, a - low[0], c - low[1], firstSolid(a, c, 2, false, 0));
            }
            for (int c = low[1]; c < high[1]; c++) {
                for (int u = low[2]; u < high[2]; u++) {
                    set(4, c - low[1], high[2] - 1 - u, firstSolid(c, u, 0, false, 4));
                    set(5, c - low[1], high[2] - 1 - u, firstSolid(c, u, 0, true, 5));
                }
            }
        }

        //Colour of the first solid voxel along a ray through the bounds on the given axis, from its high end
        // (or low end when fromLow), 0 when there is none. p and q are the other two coordinates in axis order.
        private int firstSolid(int p, int q, int axis, boolean fromLow, int face) {
            int steps = high[axis] - low[axis];
            for (int s = 0; s < steps; s++) {
                int k = fromLow ? low[axis] + s : high[axis] - 1 - s;
                int a = axis == 0 ? k : p, c = axis == 1 ? k : axis == 0 ? p : q, u = axis == 2 ? k : q;
                int o = owner[index(a, c, u)];
                if (o != 0) return shade(colours[o - 1], SHADES[face]) | colours[o - 1] & 0x0F000000 | 0x80000000;
            }
            return 0;
        }

        private void set(int face, int x, int y, int argb) {
            if (argb == 0) return;
            //NativeImage pixels are ABGR
            int abgr = (argb & 0xFF00FF00) | ((argb >> 16) & 0xFF) | ((argb & 0xFF) << 16);
            int at = (offsets[face][1] + y) * width + offsets[face][0] + x;
            pixels[at] = abgr | 0xFF000000;
            if ((argb & 0x0F000000) != 0) {
                glow[at] = abgr | 0xFF000000;
                glows = true;
            }
        }

        //Image coordinates (pixels) of a frame point on a face of the outline, grid voxel coordinates
        float[] uv(int face, float a, float c, float u) {
            return switch (face) {
                case 0 -> new float[]{offsets[0][0] + a - low[0], offsets[0][1] + c - low[1]};
                case 2, 3 -> new float[]{offsets[face][0] + a - low[0], offsets[face][1] + high[2] - u};
                default -> new float[]{offsets[face][0] + c - low[1], offsets[face][1] + high[2] - u};
            };
        }

        //Average colour per picture over the carriage's pixels, FACES order; bottom is the sides darkened. source: the
        // pictures, or only what glows in them (dark elsewhere).
        int[] faceColours(int[] source) {
            int[] result = new int[6];
            int[][] areas = {{along, across}, null, {along, up}, {along, up}, {across, up}, {across, up}};
            for (int face = 0; face < 6; face++) {
                if (areas[face] == null) continue;
                long r = 0, g = 0, b = 0, n = 0;
                for (int y = 0; y < areas[face][1]; y++) {
                    for (int x = 0; x < areas[face][0]; x++) {
                        int p = pixels[(offsets[face][1] + y) * width + offsets[face][0] + x];
                        if (p == 0) continue;
                        p = source[(offsets[face][1] + y) * width + offsets[face][0] + x];
                        r += p & 0xFF;
                        g += (p >> 8) & 0xFF;
                        b += (p >> 16) & 0xFF;
                        n++;
                    }
                }
                result[face] = n == 0 ? 0x808080 : (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
            }
            result[1] = shade(result[2], 0.6f);
            return result;
        }
    }

    //L2 geometry: boxes along the carriage, each covering the cross section of its stretch (in half block steps),
    // neighbouring stretches with the same cross section merged. Faces get image coordinates into the pictures.
    private float[] outline(int[] low, int[] high, Images images) {
        //Cross section per stretch: across0, across1, up0, up1 in grid voxels, null when empty
        List<int[]> sections = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        int first = Math.floorDiv(origin[0] + low[0], L2_STEP) * L2_STEP - origin[0];
        for (int start = first; start < high[0]; start += L2_STEP) {
            int[] section = null;
            for (int a = Math.max(start, low[0]); a < Math.min(start + L2_STEP, high[0]); a++) {
                for (int c = low[1]; c < high[1]; c++) for (int u = low[2]; u < high[2]; u++) {
                    if (owner[index(a, c, u)] == 0) continue;
                    if (section == null) section = new int[]{c, c + 1, u, u + 1};
                    section[0] = Math.min(section[0], c);
                    section[1] = Math.max(section[1], c + 1);
                    section[2] = Math.min(section[2], u);
                    section[3] = Math.max(section[3], u + 1);
                }
            }
            if (section != null) {
                //Outwards to half blocks: the outline is rough, the pictures carry the detail
                section[0] = Math.max(low[1], snap(section[0], 1, false));
                section[1] = Math.min(high[1], snap(section[1], 1, true));
                section[2] = Math.max(low[2], snap(section[2], 2, false));
                section[3] = Math.min(high[2], snap(section[3], 2, true));
            }
            sections.add(section);
            starts.add(start);
        }

        //Merge runs of equal cross sections into boxes: along0, along1 (grid voxels) + section
        List<int[]> boxes = new ArrayList<>();
        for (int s = 0; s < sections.size(); s++) {
            int[] section = sections.get(s);
            if (section == null) continue;
            int a0 = Math.max(starts.get(s), low[0]), a1 = Math.min(starts.get(s) + L2_STEP, high[0]);
            int[] last = boxes.isEmpty() ? null : boxes.get(boxes.size() - 1);
            if (last != null && last[1] == a0 && last[2] == section[0] && last[3] == section[1] && last[4] == section[2] && last[5] == section[3]) {
                last[1] = a1;
            } else {
                boxes.add(new int[]{a0, a1, section[0], section[1], section[2], section[3]});
            }
        }

        List<float[]> quads = new ArrayList<>();
        for (int b = 0; b < boxes.size(); b++) {
            int[] box = boxes.get(b);
            int[] previous = b > 0 ? boxes.get(b - 1) : null, next = b < boxes.size() - 1 ? boxes.get(b + 1) : null;
            for (int face : new int[]{0, 2, 3, 4, 5}) {
                //End faces hidden behind a neighbouring box that is at least as large there
                if (face == 4 && covers(next, box)) continue;
                if (face == 5 && covers(previous, box)) continue;
                float[] quad = new float[20];
                int[] corners = FACES[face];
                for (int n = 0; n < 4; n++) {
                    int corner = corners[n];
                    float a = (corner & 1) != 0 ? box[1] : box[0];
                    float c = (corner & 2) != 0 ? box[3] : box[2];
                    float u = (corner & 4) != 0 ? box[5] : box[4];
                    float[] uv = images.uv(face, a, c, u);
                    quad[n * 5] = (origin[0] + a) / RES;
                    quad[n * 5 + 1] = (origin[1] + c) / RES;
                    quad[n * 5 + 2] = (origin[2] + u) / RES;
                    quad[n * 5 + 3] = uv[0] / images.width;
                    quad[n * 5 + 4] = uv[1] / images.height;
                }
                quads.add(quad);
            }
        }
        return flatten(quads, 20);
    }

    //Snaps a grid coordinate on an axis to the half block grid in frame space, up or down
    private int snap(int grid, int axis, boolean up) {
        int frame = origin[axis] + grid;
        int snapped = up ? Math.floorDiv(frame + L2_STEP - 1, L2_STEP) * L2_STEP : Math.floorDiv(frame, L2_STEP) * L2_STEP;
        return snapped - origin[axis];
    }

    //Whether a touching neighbour box's cross section contains the box's
    private static boolean covers(int[] neighbour, int[] box) {
        return neighbour != null && (neighbour[0] == box[1] || neighbour[1] == box[0])
                && neighbour[2] <= box[2] && neighbour[3] >= box[3] && neighbour[4] <= box[4] && neighbour[5] >= box[5];
    }

    private static float[] flatten(List<float[]> parts, int stride) {
        float[] flat = new float[parts.size() * stride];
        for (int i = 0; i < parts.size(); i++) System.arraycopy(parts.get(i), 0, flat, i * stride, stride);
        return flat;
    }

    static int shade(int rgb, float shade) {
        return (int) (((rgb >> 16) & 255) * shade) << 16 | (int) (((rgb >> 8) & 255) * shade) << 8 | (int) ((rgb & 255) * shade);
    }
}
