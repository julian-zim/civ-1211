# Civ-1211 agent instructions

## Filesystem scope

Work in this repository and in `%USERPROFILE%\Files\Data\Minecraft\Civ-1211` only. Limit project file reads and writes to those two directories. Use Git and Gradle through their configured interfaces for authentication, dependencies, and caches.

The external directory contains `run`, including the local modpack, its settings and worlds, and installed launcher versions under `run/versions`. The source repository owns the Gradle version pins. Keep the external instance and local runtime data out of Git.

## Project references

- Read [the design document](references/DesignDocument.md) before making changes. Use it to understand how the project is intended to work.
- Update the design document whenever a change affects the current architecture, tooling, or project conventions. Keep it a description of the current design.
- Keep dated notes under [references/logs](references/logs/). Record the work done, verification, and unresolved issues. Consult the relevant notes when starting work that depends on a previous session.

## Git workflow

- Verify each finished change and commit it as a focused unit. Push the commit to `origin` on GitHub as part of finishing the change. The origin is `https://github.com/julian-zim/civ-1211.git`.
- Use the user's configured Git author and committer identity and their existing GitHub credentials for `julian-zim`. Use that account for every push. Stop and report an account mismatch or authentication failure. Never use a Codex identity, account, or token.
- Inspect the staged changes before committing. Keep credentials, game saves, local settings, third-party mod JARs, and generated outputs outside the commit. Preserve existing remote history.
