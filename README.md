# Template Mod

## Setup

Install JDK 25 for Gradle and JDK 21 for compiling the mod and running Minecraft 1.21.1.
Gradle selects the installed JDKs automatically from its standard discovery locations.

For setup instructions, please see the [Fabric Documentation page](https://docs.fabricmc.net/develop/getting-started/creating-a-project#setting-up) related to the IDE that you are using.

## Run Virtopia

Run `gradlew.bat runModpack` on Windows or `./gradlew runModpack` on macOS and Linux.
Gradle builds the project mod and starts the pack in
`%USERPROFILE%/Files/Data/Minecraft/Civ-1211/run` on Windows with Minecraft 1.21.1,
Fabric Loader 0.19.5, Fabric API 0.116.17+1.21.1 and Java 21.
The pack uses the same Intermediary mappings as MultiMC, which avoids a method-name
collision in Tom's Simple Storage under the named development mappings.

Keep the active pack JARs directly in the external instance's `run/mods` folder so Fabric can discover them and their
nested libraries. Gradle supplies Fabric API. Keep archived JARs in `run/mods/!inactive`.
The client uses the MultiMC heap settings with a 1 GiB minimum and a 12 GiB maximum.
Pass `-Pmodpack_max_heap=8G` to override the maximum.

Use `runClient` to debug the project mod with named Mojang mappings in `run/dev-client`.
The standalone Gradle server uses `run/server` for its own mods, configuration and worlds.
Loom 1.20.2 uses JDK 25 for Gradle.

See the [design document](references/DesignDocument.md) for the current project layout and version pins.

## License

This template is available under the CC0 license. Feel free to learn from it and incorporate it in your own projects.
