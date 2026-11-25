Note: Vibecoded by ChatGPT Astra 6.2
# WorldArchive for Spigot 26.3
View archived worlds in a read only state

## Usage
Create a directory `archive/` in your servers root and place saves inside of it.

The following dimension formats are supported:
- Modern (`worldname/dimensions/minecraft/overworld/region`, `worldname/dimensions/minecraft/the_nether/region`, `worldname/dimensions/minecraft/the_end/region`)
- Legacy singleplayer (`worlname/region`, `worldname/DIM-1/region`, `worldname/DIM1/region`)
- Legacy server (`worldname/region`, `worldname_nether/region`, `worldname_the_end/region`)

Nethers and ends will be linked and hidden from the autocomplete.

### Commands
- `/worldarchive view <folder name>` Loads and teleports the player to the requested world
- `/worldarchive leave` returns the player to their location before viewing worlds

### Behavior
When a player requests to visit a world, a temporary copy is made for them. when another player requests to visit the same world, they will be teleported to the same copy.

Players can place and break blocks, though changes will not persist outside the session. Players are warned of this the first time try to make a change in each world

Worlds will be unloaded when inactive for more than an hour or if the max number of temporary worlds is reached and another world visit is requested

## Build
Use JDK 25 and Maven. Run `mvn package` from the project directory to produce `target/world-archive-1.0.0.jar`.

## Todo
- Permissions
- Configuration (archive folder name, max temporary world count, inactive time)
- Language / custom string support
- Optimized world loading (copy on read? symlinks?)
- Commands to save and force reset a temporary world
