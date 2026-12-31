# evilo-plugin-copymanga

evilo plugin for CopyManga (NSFW).

## Commands

Build and test with JDK 21:

```sh
./gradlew :evilo-plugin-copymanga-core:jvmTest
./gradlew :evilo-plugin-copymanga:assemble
```

## Configure

- `evilo-plugin-copymanga/plugin-spec.json`: metadata, version, filters.
- Catalogue filters use SDK 2.1 scoped groups. Manga supports regions (`top`); manga, novels and anime support categories (`theme`) and ascending/descending update or popularity order. Status is offered only when the tags response supplies named status values. Keyword search has a separate endpoint and receives none of these parameters.
- The guest caches tag lists per media kind for five minutes. It validates selections against those lists and preserves the selected values across pagination and retries. Loading an unfiltered catalogue does not require a tags request.
- Chapters carry a stable `MediaChapter.group` ID and group name separately from the title. Legacy `Chapter` callers still receive qualified titles.
- GitHub secret `EVILO_PRIVATE_KEY_HEX`: publisher Ed25519 seed (64 hex characters).
- GitHub variable `EVILO_PUBLIC_KEY_HEX`: the app's public key derived from that seed.
- Publish: raise `descriptor.version` and `versionCode`, push tag `v<version>`. See [docs/publishing.md](docs/publishing.md).

Catalog: https://raw.githubusercontent.com/crowforkotlin/evilo-plugin-copymanga/main/catalog.json
