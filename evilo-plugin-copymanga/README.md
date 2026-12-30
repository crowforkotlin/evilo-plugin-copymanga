# CopyManga plugin

The WASI entrypoint binds `CopyMangaPlugin` to `EviloPluginService`. Portable
core code builds HTTP requests and parses responses; evilo owns asynchronous
network execution and cancellation. `CopyMangaSource` remains the legacy API 2
wrapper. Source metadata is version `1.0.4`, version code `5`, canonical ID
`crow.evilo.source.copymanga`, for manga, novels and anime. This source revision
does not replace any existing signed package or published catalog entry.

## API contract notes

Chapter and detail requests use the following endpoints and rules:

- Work details use `/api/v3/comic2/{path_word}?platform=1`, grouped chapter lists use
  `/api/v3/comic/{path_word}/group/{group}/chapters` (limit capped at 500), and
  chapter content uses `/api/v3/comic/{path_word}/chapter/{uuid}?platform=1`, all
  routed to the `mapi.*` content host family.
- Chapter content parsing reads all `chapter.contents` in server order when `words`
  is absent, and applies valid optional `words` permutations without dropping or
  duplicating pages.
- Details and chapter discovery fall back to nested `comic.groups` when top-level
  `results.groups` is absent or empty, while retaining a genuinely empty group
  object as empty rather than assuming a `default` group.
- Work API headers use `platform=1`, `version=3.1.1`, `Accept: */*`, `webp=1`, and
  omit `source` and `dt` (avoiding `source=copyApp` errors and `platform=3`
  version-dependent `code:210` rejections or content cropping). HMAC timestamps
  remain fresh per request. Empty/missing `chapter.contents` counts as a retryable
  mirror payload failure unless the provider marks content locked.

## Requests and parsing

| Operation | Request |
| --- | --- |
| Search | `/api/v3/search/comic`, encoded `q`, `q_type=`, limit 30 |
| Empty search | `/api/v3/comics?free_type=1&ordering=-datetime_updated`, limit 50 |
| Details | `/api/v3/comic2/{path_word}?platform=1` on a content mirror |
| Chapters | Fresh detail groups or discovery, then grouped `/chapters?limit=500&offset=…&platform=1` |
| Images | `/api/v3/comic/{path_word}/chapter/{uuid}?platform=1` on a content mirror |

List hosts are `api.copy202602.com` (default), `api.mangacopy.com`,
`api.copy202601.com`, `api.copy-manga.com` and `api.copy2000.online`.
Content hosts are `mapi.elfgjfghkk.club` (default),
`mapi.fgjfghkkcenter.club` and `mapi.fgjfghkk.club`; the former
`mapi.hotmangasd.com` / `g` / `f` family no longer resolves in public DNS
(NXDOMAIN, verified 2026-12-12). Both configured origins must belong to their
respective reviewed set; passing a list host for content is rejected.

A healthy session begins with the requested operation, not a probe. The list
family (manga catalogs and novels) and content family (manga details, chapter
APIs and anime) remember a successful origin independently via `storage.kv.v1`.
A carried work or chapter origin must belong to the appropriate reviewed set.
On a transport failure, try the next candidate directly. On a reachable but
unusable API payload, the plugin can reorder untried candidates once per day
per family using `/api/v3/system/network2` (`?platform=3` on the list API).
Only 2xx responses from that exact request with provider code 200 can update
the table. Flat and grouped `results.api` entries are intersected with each
family's reviewed set. Discovery never grants a new destination, starts an
unrelated API family, or restarts a partially completed page or chapter group.
Hosts without `http.transport-failure.v1` use the static routes. Without
`storage.kv.v1` routing state lasts only for the session. `media.library.v1`
keeps saved-work reopen references valid; item URLs carry no query string.

The list discovery request uses JSON, platform 3 and `source: copyApp` only
for that route table, without operation or account state. Work API requests
include `platform: 1`, `version: 3.1.1`, `Accept: */*`,
`webp: 1` and per-request `X-Auth-Timestamp`, `tapString`, HMAC-SHA256
`X-Auth-Signature`. List requests retain `COPY/3.1.1`, referer and umstring;
content mirrors retain the Android browser UA and `X-Requested-With` used by
the existing implementation. Work requests omit `source` and `dt`. The plugin
does not set cookies, blank Authorization, Host, Origin, forwarding headers or
proxy credentials. The published
client HMAC protocol constant is unrelated to the Ed25519 package-signing key.

Numeric/string code, numeric fields, optional nulls and JSON-encoded result
objects/lists are supported. Invalid numbers, mismatched manga/group/chapter
IDs, duplicate chapter IDs, malformed image orders, locked content and provider
rejection fail with their diagnostic reason. Unknown optional fields are ignored.
Missing/empty `words` preserves all returned images; valid optional permutations
are applied without dropping or duplicating pages. Returned CDN subdomain and
path are retained, limited to reviewed HTTPS `s0`, `s3`, and `sa` through `sz`
under `mangafunb.fun`. Covers, chapter images and novel illustrations use the
platform's ordinary image request defaults, without API identity or account
headers. Novel text and video streams have separate request policies.

The generic plugin fills short search pages by actual counts. Chapter groups
are carried in a five-minute per-item snapshot; absent/malformed/expired snapshots
rediscover. Default group comes first, remaining groups sort by path word, and
server order is retained within each group. Chapter batches and continuation
state are explicit, so interleaved operations share no mutable last-request state.

For work API requests, HTTP 403/404/408/421/425/5xx, invalid envelopes, missing
payloads, advertised non-empty groups with no chapters and empty chapter image
lists can trigger a retry at each remaining reviewed mirror once. This does not
retry image bytes or change their CDN origin. Business code 210/401, locks
and malformed identities/orders are not retried. The successful origin is carried
on details/chapters for subsequent operations.

## Host boundaries

Each response must match its reconstructed request URL, including query. The
SDK contains no portable WASI URL parser dependency, so byte-exact binding is
retained rather than accepting a different origin/path/query. Ktor-normalized
URL equivalence is not established as the reported failure and remains a
compatibility consideration for noncanonical IDs.

When negotiated, `http.transport-failure.v1` resumes network failures and
transport timeouts with `statusCode = 0`. This means no response, not an HTTP
status. If all candidates fail, report no response or preserve an earlier real
HTTP error. Policy failures, cancellation and response limits do not use this
continuation. A failed operation never publishes a partial chapter list.

The host bounds requests/responses and disables redirects and ambient cookies.
Plugin code retains reviewed origins and CDN limits. SDK 2.0.0 has no serialized
per-origin permission field; these plugin restrictions are not a host-enforced
permission declaration. Installation/signature verification does not prove code
safety. No trust key, automatic permission approval, dynamic domain discovery,
proxy, login, history, downloads or restricted-content access is added. CORS
still applies in browsers.

## Licensing

MIT; see the root `LICENSE`. Software licensing does not grant rights to
redistribute provider content.

## Release and regression sources

Follow the root README and `docs/publishing.md`. Keep original `1.0.0` release
bytes/hashes/source references immutable. A new signed release requires actual
source revision, external publisher-owned authority and export-generated hashes.
No signing key or sample trust identity is copied for this correction.

The regression tests use fixtures to check list and content routing, retry
limits, image URLs and headers, chapter order with and without `words`, and
source identity. They do not contact the provider or verify CDN availability.

From the repository root, use JDK 21 and a compatible Node.js runtime:

```sh
./gradlew :evilo-plugin-copymanga-core:jvmTest :evilo-plugin-copymanga-core:wasmWasiNodeTest
./gradlew :evilo-plugin-build-logic:plugin:test :evilo-plugin-copymanga:compileKotlinWasmWasi
```
