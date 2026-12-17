# `.github/`

- `workflows/ci.yml`: every push to main and every pull request (see its header).
- `workflows/release.yml`: a `v*` tag's draft release, and a published release's Gradle plugin
  (see its header).
- `minisign.pub`: the public half of Propel's release signing key, the same in every Propel
  repository. `propel` compiles it in to verify every `module.json` before it installs or updates
  a module, and `release.yml` checks its signatures against it.

## Secrets

| Secret                  | For                                                                   |
|-------------------------|-----------------------------------------------------------------------|
| `MINISIGN_SECRET_KEY`   | signing `module.json` and `SHA256SUMS`; a release is refused without   |
| `MINISIGN_PASSWORD`     | that key's password, if it has one                                     |
| `GRADLE_PUBLISH_KEY`    | publishing the `dev.propelmc` Gradle plugin when a release is published |
| `GRADLE_PUBLISH_SECRET` | the same                                                               |

## The placeholder key

Until the first coordinated release of Propel, `minisign.pub` is a **placeholder**: a key
whose secret half was never kept, so nothing verifies against it and `release.yml`'s preflight
refuses to run while its comment says `PLACEHOLDER`. For that release:

1. Store the release key's secret key file contents as the `MINISIGN_SECRET_KEY` Actions secret
   (and its password, if any, as `MINISIGN_PASSWORD`). The key pair is generated once, offline
   (`minisign -G`), for every Propel repository that publishes releases.
2. Replace `minisign.pub` with the public key file that `propelmc/propel` commits
   (`untrusted comment: Propel release key`): the two must be byte-identical.
