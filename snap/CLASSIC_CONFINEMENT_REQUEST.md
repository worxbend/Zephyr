# Classic confinement request: zephyr

Use the text below to open a topic in the Snapcraft forum's
[`store-requests` / `classic-confinement` category][forum-category] after the
`zephyr` name is registered.

---

- **name:** `zephyr`
- **description:** Zephyr is a desktop interface for SDKMAN. It inventories
  installed JDKs and SDKs, previews and performs SDKMAN transactions, manages
  project `.sdkmanrc` environments, and launches terminals with selected host
  toolchains activated.
- **snapcraft:**
  https://github.com/worxbend/Zephyr/blob/main/snap/snapcraft.yaml
- **upstream:** https://github.com/worxbend/Zephyr
- **upstream-relation:** I am the upstream developer, repository owner, and
  Snap publisher.
- **supported-category:** Tools for local, non-root user driven configuration
  of/switching to development workspaces/environments.
- **reasoning:** Zephyr implements the SDKMAN API v2 and `$SDKMAN_DIR` layout
  natively in pure Kotlin, working standalone or alongside an existing SDKMAN
  CLI installation without invoking Bash or sourcing shell scripts. It manages
  the user's host-installed toolchains at `$HOME/.sdkman` or another
  user-selected `SDKMAN_DIR` path (including custom paths outside `$HOME`),
  performs install, uninstall, default-switching, and metadata refresh
  operations, reads and writes project `.sdkmanrc` files across user
  workspaces, and launches the user's host terminal emulator with selected
  host-installed JDKs and SDKs activated on `PATH` and `<CANDIDATE>_HOME`.

  Strict interfaces such as `home`, `personal-files`, and desktop portals can
  grant access to selected data, but they cannot access arbitrary user-selected
  `SDKMAN_DIR` directories outside `$HOME`, expose host-installed SDKMAN
  toolchains in activated host shells, or launch arbitrary host terminal
  emulators.
  Bundling a separate SDKMAN directory and toolchain set inside a strictly
  confined snap would isolate and replace, rather than manage, the user's host
  development environment and would not satisfy the application's purpose.

  All operations are initiated by the logged-in, non-root user. Mutating
  operations are shown in an explicit transaction preview before execution;
  Zephyr is not a system-management daemon and does not require root access.

I understand that strict confinement is generally preferred over classic. I
evaluated the available interfaces, but they do not provide arbitrary
`SDKMAN_DIR` workspace access and host terminal activation with host-installed
toolchains required by this application.

---

Canonical lists Zephyr's category as supported, while still requiring manual
publisher vetting and technical review. Keep the forum topic URL after
submission; Store reviewers attach it to the snap declaration when approval is
granted.

[forum-category]: https://forum.snapcraft.io/t/about-the-classic-confinement-category/43830
