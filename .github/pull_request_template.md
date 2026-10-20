## What

<!-- One or two sentences: what changes for the people in a loop, or for us. -->

## Why

<!-- The issue (#123) or the reason. -->

## How it was tested

- [ ] `make test` (EntercomKit)
- [ ] On devices: <!-- which phones / Macs, which transport, what you checked -->
- [ ] Android: `make build-android` <!-- if Android/ changed -->

## Checklist

- [ ] Commit subjects start with the area: `app:`, `core:`, `ble:`, `mpc:`, `voice:`, `loop:`, `listen:`, `locked:`, `widgets:`, `android:`, `ci:`, `docs:` (the release changelog groups by it)
- [ ] People in a loop are "members" in UI, docs and code
- [ ] `project.yml` changed? Ran `make generate` and committed the regenerated project
- [ ] Wire format changed? Fixtures regenerated and reviewed
