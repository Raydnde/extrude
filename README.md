# Extrude

Fabric mod for Minecraft 1.21.11 that turns block textures into real 3D voxel relief, which shaders light and shadow like normal geometry. It also adds voxel destruction: hold a mace, left-click to smash, right-click to plant a wall bomb (singleplayer).

## Use

1. Install Fabric Loader, Fabric API, Sodium and Iris, then put `extrude-*.jar` in `mods/`.
2. Enable the [SPBR](https://modrinth.com/resourcepack/spbr) resource pack (required). Extrude builds the relief from the height maps of LabPBR packs (alpha of `*_n.png`); textures the pack doesn't cover fall back to their brightness. Without a LabPBR pack everything stays flat.
3. Use a LabPBR shader for the lighting and shadows. [Kappa](https://modrinth.com/shader/kappa-shader) is recommended (that's what it's tuned on); Complementary works too.

Settings live in `config/extrude.properties` (created on first start, every key explained there) and are re-read on F3+T.

## Build

`./gradlew build` → `build/libs/`

License: AGPL-3.0
