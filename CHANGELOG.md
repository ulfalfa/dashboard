# Changelog
## v0.6.1 - 2026-12-03

### Bug fixes

- Derive versionCode from the version instead of the run number (#4)
## v0.6.0 - 2026-12-02

### Bug fixes

- Report certificate errors instead of showing a blank page

### Features

- Confirm portal access on the board instead of Basic auth

### Maintenance

- Install git-cliff directly so releases work on GitHub Enterprise (#2)
- Point gh at the enterprise host when creating the release (#3)
## v0.5.0 - 2026-11-11

### Features

- Show any URL on the board via API and portal (#14)
## v0.4.3 - 2026-11-10

### Maintenance

- Derive release version from conventional commits (#13)
## v0.4.2 - 2026-11-10

### Bug fixes

- Send real desktop user agent in desktop mode (#12)
## v0.4.1 - 2026-11-10

### Bug fixes

- Desktop user agent, selectable per page (#11)
## v0.4.0 - 2026-11-10

### Bug fixes

- Apply explicit scale at 100% zoom (#9)

### Features

- Portal status view, remote control and memory warnings (#10)
## v0.3.1 - 2026-11-10

### Bug fixes

- Use WebView zoom instead of View scale to stop flicker on Android 16 (#8)
## v0.3.0 - 2026-11-07

### Features

- Add adaptive app icon (#7)

### Maintenance

- Add MIT license (#6)
## v0.2.0 - 2026-11-07

### Features

- Render delay, renderer watchdog, home launcher autostart
- Protect settings portal with basic auth
- Preload next page, per-page reload option
## v0.1.0 - 2026-11-07

### Features

- Add rotating web dashboard app with settings portal and CI/release pipeline
