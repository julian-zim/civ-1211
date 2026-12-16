# Civ-1211 design

## Purpose

This repository is the Fabric mod development workspace for Virtopia on Minecraft 1.21.1. The source separates common code and resources in `src/main` from client-only code and resources in `src/client`. The mod currently uses the template identifier `template-mod`.

## Toolchain and versions

| Component | Version | Source of truth |
| --- | --- | --- |
| Minecraft | 1.21.1 | `gradle.properties` |
| Fabric Loader | 0.19.5 | `gradle.properties` |
| Fabric API | 0.116.17+1.21.1 | `gradle.properties` |
| Fabric Loom | 1.20.2 | `gradle.properties` |
| Gradle | 9.9.4 | `gradle/wrapper/gradle-wrapper.properties` |
| Gradle daemon | JDK 25 | `gradle/gradle-daemon-jvm.properties` |
| Compilation and game runtime | Java 21 | `build.gradle` |

Gradle expands the pinned Loader version into the mod metadata. The development source uses Mojang mappings. Loom remaps the distribution JAR to Intermediary.

## Launch configurations

- `runModpack` and IntelliJ's **Virtopia Client** launch the full pack from `%USERPROFILE%\Files\Data\Minecraft\Civ-1211\run` on Windows. The launcher falls back to `HOME` where `USERPROFILE` is unavailable. Gradle adds the freshly remapped project JAR and the pinned Fabric API. Fabric discovers the original pack JARs and nested libraries from that game directory. Using Intermediary matches MultiMC and avoids the method-name collision in Tom's Simple Storage with Mojang mappings.
- `runClient` runs the project mod in the repository-local `run/dev-client` for debugging with Mojang mappings. `runServer` uses the repository-local `run/server` for standalone server development.
- The full client uses Java 21 with ZGC, a 1 GiB initial heap, and a 12 GiB default maximum. The Gradle property `modpack_max_heap` overrides the maximum.

## Local game data and Git

The external `run` directory holds active mod JARs in `mods`, configuration in `config`, saves, resource packs, shader packs, and installed launcher profiles in `versions`. The profiles describe local installations. Gradle's pinned versions determine what the build and launch tasks resolve.

Source, build scripts, the Gradle wrapper, and project references live in Git. Runtime data, launcher profiles, generated outputs, and local IDE state remain local. The GitHub Actions workflow builds the source using JDK 21 and 25 and publishes the resulting mod artifacts to the workflow run.
