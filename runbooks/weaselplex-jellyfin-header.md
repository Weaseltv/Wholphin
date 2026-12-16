# WeaselPlex streaming tile check on Jellyfin 10.11.5

December 15, 2026 · Follow-up to the [collection query benchmark](weaselplex-jellyfin-collections-2026-12-15.md)

For a known streaming tile, prefer a fresh listing of the signed-in viewer’s tagged Home row. Use the selected ID only if that row still contains it. Both reduced responses matched the requested title and artwork fields on this fixture. Both omitted the poster aspect ratio. Keep the typed membership count, session and parental checks. A missing or unavailable tile cannot confirm a saved list.

## Fixture and queries

The [header benchmark](../scripts/bench-jellyfin-header.py) reused the original driver’s pinned image in a separate disposable container on `srv1160496`, with one CPU, 1,280 MiB of memory, temporary storage and only loopback networking. It created fresh synthetic accounts and a single service collection containing four movies and two series. The library also had two spare movies. The driver uploaded a generated 48 × 72 PNG poster and a 128 × 72 PNG backdrop. It set a genre, tagline, provider ID, overview, sort title and tags.

For the ordinary viewer, the driver first found the service on the viewer’s collection listing. It then compared three reads with that viewer’s login and user ID.

* **Direct** used the existing full `GET /Items/{id}` response as a reference.
* **Projection** used `GET /Items` with the listed ID in `ids`.
* **Home row** used `GET /Items` with `includeItemTypes=BoxSet`, `recursive=true` and `tags=WeaselPlex Streaming`. The client looked for the selected ID in the returned items.

Both list queries requested `Tags,Overview,SortName,Etag,ProviderIds,Genres,Taglines` with user data and totals disabled. ID, type, name, all seven requested fields, image tags, backdrop tags and the image blur hash field matched the direct response in the timed rounds. The direct response supplied `PrimaryImageAspectRatio=0.6666666666666666`. Neither reduced response supplied that field. The lab checked artwork metadata, without testing Android rendering.

## Timing

One warmup per query preceded ten interleaved rounds. The order rotated and reversed. The 30 timed requests and three warmups completed without failures. Numbers are local curl elapsed milliseconds through the last byte. Bytes are median uncompressed response body sizes.

| Query | Warmup | Median | Range | Bytes | Samples in order |
| --- | ---: | ---: | ---: | ---: | --- |
| Direct | 25.812 | 8.379 | 4.726–11.514 | 1,731 | 7.662, 8.670, 11.514, 9.646, 11.082, 6.785, 4.956, 9.852, 8.088, 4.726 |
| Projection | 43.324 | 6.792 | 4.834–16.144 | 1,015 | 7.535, 4.834, 5.303, 8.079, 7.594, 16.144, 5.208, 6.048, 12.614, 5.424 |
| Home row | 47.557 | 10.049 | 7.523–14.895 | 1,015 | 9.111, 10.490, 7.799, 7.666, 14.895, 9.607, 12.838, 13.201, 12.047, 7.523 |

The Home row was slower than the direct read on this small fixture. A real Home row can contain many tiles, and a full parent read can involve thousands of children. Measure that combination before claiming a speedup. This run excludes production networking, app decoding, rendering and remote input.

## Correctness checks outside the timing batch

* Linking an episode increased the full parent’s `ChildCount` from 6 to 7. The viewer’s nonrecursive `Movie,Series` count stayed at 6. The projection omitted `ChildCount`.
* Replacing the streaming tag with an unrelated tag and then removing that replacement kept the collection on the ordinary collection listing. Both individual metadata reads reflected the changed tags. The tagged Home row omitted the tile in both cases.
* After restoring the streaming tag, the driver used a second viewer with a rating ceiling. Each policy variant started from that viewer’s original policy. The driver read only ordinary catalogue listings for these cases, without supplying any item IDs or measuring response times.

| Viewer policy | Tagged Home tiles | All box sets | Movies and series across the library |
| --- | ---: | ---: | ---: |
| Rating ceiling 5 | 1 | 1 | 6 |
| No enabled libraries | 0 | 0 | 0 |
| Block the tag on the box set itself | 0 | 0 | 6 |
| Block unrated Movie, Series and Other | 1 | 1 | 6 |

The unrated setting did not remove this tile. All fixture movies and series had ratings. The listing checks do not establish equivalent authorization behavior for individual item reads. Keep the application’s access checks and distinguish a successful empty listing from a connection or authentication failure.

## Reproduce

With the pinned image already present and the local Docker socket available, run `python3 scripts/bench-jellyfin-header.py` from this repository. The script takes no server address or credentials. It reports JSON Lines, aborts on HTTP or transport failure and removes its container. The first exploratory run checked two response shapes without timing. The reported results came from a second fresh container with all three shapes.
