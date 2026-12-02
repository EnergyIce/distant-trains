package io.github.energyice.distanttrains.link;

//Create's 16 train map colours (Train.mapColorIndex, picked in the station screen), sampled from
// textures/gui/trainmap_sprite_sheet.png: the sprite's wall colour and its outline colour. Shared by the client
// Distant Trains' renderer and the BlueMap overlay.
public final class MapColours {
    public static final int[] WALLS = {0x696A6A, 0x8E6348, 0x67BF31, 0x3D6EBD, 0x303036, 0xB63A3A, 0x23853F, 0xA558C0,
            0x4A555A, 0xEC9E37, 0x22AFAF, 0xDF68BD, 0x8A8A83, 0xE0B73E, 0x44C0D0, 0xF9B3BF};
    public static final int[] OUTLINES = {0x000000, 0x4A3327, 0x1D674B, 0x313969, 0x1D1D1F, 0x6A2033, 0x164528, 0x682376,
            0x262E31, 0xB65C3A, 0x166B71, 0x833A67, 0x4A555A, 0xC5774E, 0x337183, 0x9E465F};

    private MapColours() {}

    //A train's map colour index as stored, kept within the 16 colours
    public static int index(int mapColorIndex) {
        return Math.floorMod(mapColorIndex, WALLS.length);
    }
}
