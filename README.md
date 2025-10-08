# MavenMirror

Mirror Maven artifacts (including **SNAPSHOTs**) from one or more repositories into a local filesystem directory.

Designed to work well with **GitHub Packages** and other Maven repos, without giving customers access to your source repo.

- Pulls **`maven-metadata.xml`**, **POMs**, **JARs**, optional **classifiers** (e.g. `sources`, `javadoc`), and optional **`.asc`** signatures.
- Fetches or **computes** checksum sidecars (`.sha1`, `.md5`, `.sha256`, `.sha512`) so your mirror is complete even if the upstream doesn’t publish them.
- Skips files that already exist, uses **conditional GETs** for metadata, and retries transient failures.
- Supports **per-line repo fragments** (or full per-line base URLs) in `--gav-file` to mirror from multiple repos in one run.

## Requirements

**JBang**: https://www.jbang.dev/



## Quick Start

```bash
# Single GA from a single repo
jbang MavenMirror.java \
  --repo https://maven.pkg.github.com/YourOrg/your-repo \
  --ga com.example:demo \
  --dest ./mirror
```

## Using a GAV file (with per-line repo fragment)

```
# gavs.txt
repo-a:com.example:lib-a
repo-b:com.example:lib-b
# You can also use a full URL on a line:
# https://packages.example.com/maven2:org.acme:lib-c
# Or omit the fragment to use the global --repo:
# org.foo:bar
```

```bash
jbang MavenMirror.java \
  --repo https://maven.pkg.github.com/YourOrg \
  --gav-file gavs.txt \
  --dest ./mirror \
  --include-snapshots --include-releases \
  --hashes sha1,md5,sha256,sha512 \
  --verbose
```

## Authentication (GitHub Packages, private repos)

Provide GitHub user + token via flags or environment:

```bash
# flags
--user <github-username> --token <PAT_with_read:packages>

# OR environment
export USER=<github-username>
export TOKEN=<personal-access-token>
```

## Common Options

| Option                  | Default                  | Description                                                  |
| ----------------------- | ------------------------ | ------------------------------------------------------------ |
| `--repo`                | *(required)*             | Base repo URL (e.g., `https://maven.pkg.github.com/OWNER[/REPO]` or `https://repo1.maven.org/maven2`) |
| `--ga`                  |                          | One or more `groupId:artifactId` (comma-separated). Can combine with `--gav-file`. |
| `--gav-file`            |                          | File with one entry per line: `repoFrag:group:artifact`, `group:artifact`, or `https://..:group:artifact`. |
| `--dest`                | *(required)*             | Local mirror root directory.                                 |
| `--include-snapshots`   | `true`                   | Include `*-SNAPSHOT` versions.                               |
| `--include-releases`    | `true`                   | Include non-snapshot versions.                               |
| `--versions`            | *(all)*                  | Comma-separated list to restrict versions globally (e.g., `1.9.2,2.0.0-SNAPSHOT`). |
| `--extensions`          | `jar,pom`                | File types for **releases**.                                 |
| `--classifiers`         | `sources,javadoc`        | Extra classifiers (for **releases**) to pull alongside main artifact. |
| `--signatures`          | `true`                   | Try to fetch `.asc` signatures and generate their hashes as well. |
| `--hashes`              | `sha1,md5,sha256,sha512` | Which checksum sidecars to ensure for each file.             |
| `--parallel`            | `8`                      | Concurrent downloads.                                        |
| `--retries`             | `3`                      | Retry count for 429/5xx/timeouts.                            |
| `--timeout-sec`         | `30`                     | Per-request timeout.                                         |
| `--refresh`             | *(off)*                  | Force re-download even if files already exist; ignore local cache. |
| `--dry-run`             | *(off)*                  | Print the plan; do not write files.                          |
| `--verbose`             | *(off)*                  | Extra logs (helpful for diagnosing URL/auth issues).         |
| `--force-remote-hashes` | *(off)*                  | Always attempt to download hash sidecars; by default they’re **skipped** on GitHub Packages and computed locally. |
| `--user`, `--token`     |                          | Basic auth (or use `GHP_USER`/`GHP_TOKEN`).                  |

## Examples

```bash
jbang MavenMirror.java \
  --repo https://repo1.maven.org/maven2 \
  --ga org.apache.commons:commons-lang3 \
  --dest ./mirror \
  --include-snapshots=false --include-releases \
  --extensions jar,pom \
  --classifiers sources \
  --hashes sha1,sha256

```

## Restrict to specific versions

```bash
jbang MavenMirror.java \
  --repo https://repo1.maven.org/maven2 \
  --ga org.slf4j:slf4j-api \
  --versions 1.7.36,2.0.13 \
  --dest ./mirror
```

## Dry run (see the plan without writing)

```bash
jbang MavenMirror.java \
  --repo https://maven.pkg.github.com/YourOrg/your-repo \
  --ga com.example:demo \
  --dest ./mirror \
  --dry-run --verbose
```

----

# How it works (internals)

### 1) Planning (cache-aware)

- For each coordinate (from `--ga` and/or `--gav-file`), compute the G/A path: `groupId` → folder path + `artifactId`.
- **GA-level `maven-metadata.xml`** is fetched with a **conditional GET** (`If-Modified-Since`) if you already have a local copy.
  - `200 OK` → new metadata is saved
  - `304 Not Modified` → local metadata is reused
- Parse `versions` from the GA metadata, then filter by:
  - `--include-snapshots` / `--include-releases`
  - `--versions` (if provided)
- For **snapshot versions**:
  - Fetch **version-level** `maven-metadata.xml` (also conditional) and read `snapshotVersions` to get *timestamped* filenames.
- For **release versions**:
  - Construct filenames for main artifact (`.<ext>`) and requested **classifiers** (`-sources`, `-javadoc`, etc.).
- **Skip scheduling** any file whose exact output path already exists (unless `--refresh`).
- For each “main” file considered (including metadata, POMs, JARs, `.asc`):
  - **Hash sidecars**:
    - On **GitHub Packages** (detected by host `maven.pkg.github.com`), the tool **does not** try to download sidecars by default (most repos do not publish them) — it will compute them locally later.
    - You can force remote sidecar download attempts with `--force-remote-hashes`.
    - The planner never creates “hash-of-hash” tasks (e.g., `.pom.sha256.sha1`).

**Deduplication:** all planned downloads are de-duplicated by local output path.

### 2) Downloading

- Parallel pool with bounded concurrency (`--parallel`).
- Respects **Basic Auth** if credentials are provided.
- Retries on `429` and `5xx` with jittered backoff (`--retries`).
- Preserves upstream `Last-Modified` timestamp when present.

### 3) Post-processing: checksums

- For **every main file** encountered (downloaded or pre-existing), the tool ensures sidecars exist for the algorithms listed in `--hashes`.
- If a sidecar wasn’t downloaded (404, skipped on GHP, etc.), it is **computed locally** and written as a hex digest + newline (Maven Central style).
- This includes `maven-metadata.xml` files, POMs, JARs, and `.asc` files (if present).

### 4) URL safety

- A robust joiner builds remote URLs: preserves `scheme://`, trims stray slashes in path parts, and normalizes the URI.
- Prevents bad forms like `https:///…` or `…pom.sha256.sha1`.

## Directory layout

Within `--dest`, files are written under the canonical Maven structure:

```xml
<dest>/
  org/example/demo/
    maven-metadata.xml
    1.2.3/
      demo-1.2.3.pom
      demo-1.2.3.pom.sha256
      demo-1.2.3.jar
      demo-1.2.3.jar.sha256
      demo-1.2.3-sources.jar
      demo-1.2.3-sources.jar.sha256
    1.2.4-SNAPSHOT/
      maven-metadata.xml
      demo-1.2.4-20250102.123456-1.pom
      …
      …
</dest>

```

## Notes & tips

- **Duplicate folder names are normal** when the repo name equals the artifactId on GitHub Packages, e.g.:
   `https://maven.pkg.github.com/YourOrg/your-repo/org/your/repo/your-repo/...`
- **401 Unauthorized**: check `--user/--token` (or `GHP_USER/GHP_TOKEN`) and token scopes.
- **404 Not Found** for sidecars on GitHub Packages is common—they’re usually not published; the tool will compute them locally.
- **Conditional GETs** save bandwidth/time for metadata when re-running frequently.
- **`--refresh`** is your “full refetch”; otherwise existing files short-circuit downloads.
- **`--dry-run`** shows exactly what would be downloaded and where.

## Troubleshooting

**I get `https:///…` URI errors.**

Your base URL had extra slashes. This version’s joiner normalizes paths; still, pass clean bases (e.g., `https://host/path`, no trailing `/` needed).

**“Discovered 0 version(s)” but metadata lists versions.**
 Confirm `--include-snapshots/--include-releases` and `--versions`. Also ensure you’re parsing the correct GA (group mapping must match).

**401 on GitHub Packages when the URL works in a browser.**

Browsers may use cached auth/cookies. CLI must send Basic Auth. Provide `--user/--token` or env vars.

