# TermSail Feature Map

Consolidated 2026-12-20 from: RiRi's Termius screenshots (Vaults/Hosts/Connections/Settings/session view),
docs.termius.com (cached + fetched), termius.com marketing nav, and third-party reviews.
Goal: feature-parity where it matters, better where Termius is proprietary or paywalled.
Status legend: DONE = verified on device or in code; PARTIAL = exists, incomplete; MISSING = not built.

## 1. Hosts & connection management
| Termius feature | TermSail status |
|---|---|
| Saved hosts, one-click connect | DONE (Hosts page, tiles, quick-parse `ssh user@host -p port`) |
| Recent connections list | PARTIAL (recents persist; no dedicated UI on Connections tab) |
| Groups / sections / labels | MISSING |
| Search hosts | PARTIAL (search affordance exists; verify wiring) |
| Sort (A-Z) | PARTIAL (sortAsc pref exists; verify UI toggle wired) |
| Per-host custom icon / color | MISSING |
| Wake-on-LAN per host | DONE (MAC auto-discovered on connect via ARP table then remote probe; manual field as override; long-press menu sends magic packet) |
| Host notes / metadata | MISSING |
| Quick-connect bar on Connections tab | PARTIAL (parse exists in HostConfig.parseQuick; no Connections-tab UI yet) |
| Ways to connect: SSH / Mosh / Telnet / serial / Local(adb) / LAN discovery | PARTIAL (SSH only) |

## 2. Credentials & security
| Termius feature | TermSail status |
|---|---|
| Keychain (encrypted vault: keys, passwords, certs) | DONE v1 (KeychainStore: live index of filesDir/keys + password entries + Settings manager + host-dialog picker; at-rest via app-private dir + platform FBE, no account) |
| Hosts reference keychain entries | MISSING |
| Known hosts manager (view/delete fingerprints) | PARTIAL (TOFU prompt + stored fingerprints; no UI) |
| Host key verification on connect | DONE (TOFU dialog, SHA256 fingerprints) |

## 3. Session tools
| Termius feature | TermSail status |
|---|---|
| Snippets (saved commands, insert into session) | DONE (SnippetStore JSON + Snip chip on hotkey strip + insert/manage dialogs) |
| Port forwarding rules (local/remote/dynamic) | MISSING |
| SFTP file browser / transfer | MISSING |
| Terminal autocomplete (incl. AI suggestions) | MISSING (Termux engine has no built-in autocomplete) |
| Session tabs / multi-session | DONE |
| Hotkey bar (ctrl/esc/tab/arrows/copy/paste) | DONE |
| Terminal emulator (VT100/xterm-256, resize, scrollback) | DONE (vendored Termux engine, verified on device) |
| Font / palette / size / terminal type / scrollback / bell | DONE |

## 4. Data & sync
| Termius feature | TermSail status |
|---|---|
| Vaults (Personal + Team), encrypted cloud sync | INTENTIONALLY ABSENT (differentiator: local-first, no account) |
| Export / import hosts & credentials | DONE v1 (Settings Backup & restore: zip of hosts/snippets/keychain JSON + keys dir via SAF; import re-inits all stores) |
| Logs (session/connection log viewer) | MISSING (logcat only) |

## 5. Deliberate "better than" principles
- No account, no cloud, no subscription gates on core features (Termius gates port forwarding/snippets behind tiers).
- All data in plain JSON + standard SSH key formats on disk; one-tap export/import.
- Own vector icon set; no proprietary raster assets.
- Diagnostics buildable in behind a flag; shipping build quiet.

## Build order (tasks in session checklist)
1. cleanup-diag: strip TermSailDiag instrumentation for quiet shipping build.
2. Phase 1: Connections parity + host depth (recents UI, groups, wired search/sort, per-host icons, ways-to-connect).
3. Phase 2: Keychain + Snippets.
4. Phase 3: Port forwarding UI + Known-hosts manager + Logs viewer.
5. Phase 4: SFTP over sshj.
6. Phase 5: LAN discovery + Local/adb + icon set.

## Sources
- docs.termius.com/ (cached de86a5f0b05d): vaults, groups, hosts model; encrypted storage of Hosts, Groups, SSH keys, Snippets, Port Forwarding rules, Known Hosts.
- docs.termius.com port-forwarding page (79512d1ca0d7): local/remote/dynamic tunneling.
- termius.com nav (e6670a335be7): SFTP, Workspace, Hosts, Keychain, Port forwarding, Snippets, Known Hosts, Logs.
- josiahcole.com review (0162e7b50ffe): one-click saved hosts, autocomplete, SFTP, port forwarding, encrypted vault.
- termius.com free-ssh-client page (e55e03d9ee3c): SSH/Mosh/Telnet/serial, SFTP, vault.
- RiRi screenshots 2026-12-20 01:37 (Vaults hub, Hosts list, Connections tab, Settings, session view).