# Gold Gem (Fabric, Minecraft 26.3, server-side)
1. Push this folder to a GitHub repo. 2. Actions tab -> `build` -> download artifact `goldgem-jar`.
3. Put the main jar (not -sources) in the server `mods/` folder with Fabric API 0.170.0+26.3.
In game (op): `/goldgem` gives the item. Hold it in the OFFHAND to activate.
Likeliest compile fix points if 26.3 changed names: Commands.hasPermission, Identifier, DustParticleOptions, ServerLevel.sendParticles.
