# jfrtofp-server

## [Unreleased]

- Bundle jfrtofp 0.0.16 (several JFR files as several processes in one profile, profiler.WallClockSample recognised as execution sample)

## [0.0.16]

- Security: bind to `127.0.0.1` by default instead of all interfaces; use `--host <addr>` or
  `-Djfrtofp.server.host=<addr>` to bind elsewhere
- Security: CORS only allows the server's own origin (and the origin of `firefox.profiler.base.url`)
  instead of any origin
- Security: `/files/{name}.json.gz` no longer reads files outside the served (working) directory;
  absolute paths, separators, `..` and encoded variants give 404 instead of a redirect

## [0.0.14]

- Update jfrtofp to 0.0.13 (modal-bucket interval estimation fix)

## [0.0.13]

- Update jfrtofp to 0.0.12 (marker fixes, Config API, heapAddressBits fix)
- Drop Kotlin runtime dependency; replace `kotlin.Pair` with `java.util.AbstractMap.SimpleEntry`

## [0.0.12]

- Initial release tracking jfrtofp 0.0.11 (pure-Java converter, CJFR support)
