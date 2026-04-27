///usr/bin/env jbang --java 24 "$0" "$@" ; exit $?
//DEPS info.picocli:picocli:4.7.5
//JAVA 24

import picocli.CommandLine;
import picocli.CommandLine.*;

import javax.xml.parsers.*;
import javax.xml.xpath.*;
import org.w3c.dom.*;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

@Command(
  name="MavenMirror",
  mixinStandardHelpOptions=true,
  description="Mirror Maven coordinates (groupId:artifactId) including releases/SNAPSHOTs; supports per-line repo fragments in --gav-file; uses cache, conditional GETs, and computes missing checksum sidecars."
)
public class MavenMirror implements Runnable {

  // ===== CLI options =====
  @Option(names="--repo", required=true,
      description="Base repository URL (e.g., https://repo1.maven.org/maven2 or https://maven.pkg.github.com/OWNER)")
  String repoBase;

  @Option(names="--ga", split=",",
      description="Coordinate(s) as groupId:artifactId (comma-separated). Can be combined with --gav-file.")
  List<String> gaList;

  @Option(names="--gav-file",
      description="""
      Path to a file with one entry per line. Supported formats:
        - groupId:artifactId
        - repoFragment:groupId:artifactId   (uses --repo/<repoFragment>)
          (If repoFragment starts with http(s)://, it is treated as an absolute repo base)
      Lines starting with # or // and blank lines are ignored.""")
  Path gavFile;

  @Option(names="--dest", required=true,
      description="Destination directory to write mirrored files.")
  Path dest;

  @Option(names="--user", description="Username for Basic auth (or set GHP_USER env).")
  String user;

  @Option(names="--token", description="Token/password for Basic auth (or set GHP_TOKEN env).")
  String token;

  @Option(names="--versions", split=",",
      description="Limit to these versions (comma-separated) for *all* coordinates. Defaults to ALL in metadata.")
  List<String> onlyVersions;

  @Option(names="--include-snapshots", negatable=true, defaultValue="true",
      description="Include SNAPSHOT versions. Default: true.")
  boolean includeSnapshots;

  @Option(names="--include-releases", negatable=true, defaultValue="true",
      description="Include release versions. Default: true.")
  boolean includeReleases;

  @Option(names="--classifiers", split=",",
      description="Extra classifiers to fetch for RELEASES (e.g., sources,javadoc,linux-x86_64). Default: sources,javadoc.")
  List<String> extraClassifiers = List.of("sources", "javadoc");

  @Option(names="--extensions", split=",",
      description="File extensions for RELEASES. Default: jar,pom.")
  List<String> releaseExts = List.of("jar", "pom");

  @Option(names="--hashes", split=",",
      description="Checksum sidecars to fetch/compute. Default: sha1,md5,sha256,sha512.")
  List<String> hashExts = new ArrayList<>(List.of("sha1","md5","sha256","sha512"));

  @Option(names="--signatures", negatable=true,
      description="Also fetch .asc (and their hashes) when present. Default: true.")
  boolean includeSignatures = true;

  @Option(names="--parallel", description="Max concurrent downloads. Default: 8.")
  int parallel = 8;

  @Option(names="--retries", description="HTTP retry attempts on 5xx/429/timeouts. Default: 3.")
  int retries = 3;

  @Option(names="--timeout-sec", description="Per-request timeout seconds. Default: 30.")
  int timeoutSec = 30;

  @Option(names="--dry-run", description="Print planned downloads without writing files.")
  boolean dryRun = false;

  @Option(names="--verbose", description="Print extra debug info.")
  boolean verbose = false;

  @Option(names="--compute-missing-hashes", negatable=true, defaultValue="true",
      description="Compute & create checksum sidecars locally if remote sidecars are missing. Default: true.")
  boolean computeMissingHashes;

  @Option(names="--refresh", description="Force re-download even if file exists; ignore conditional GETs.")
  boolean refresh = false;

  @Option(names="--force-remote-hashes", description="Always try to download hash sidecars; override GitHub-Packages auto-skip.")
  boolean forceRemoteHashes = false;

  @Option(names="--fast",
      description="Trust existing local files: skip hash sidecar fetch/compute and .asc fetch when the main file already exists. Still discovers new versions. Default: false.")
  boolean fast = false;

  @Option(names="--check-access",
      description="Probe each repo/coordinate with a quick HEAD on maven-metadata.xml to verify credentials and access, then exit. Exits non-zero if any probe is denied (401/403) or errors out.")
  boolean checkAccess = false;

  // ===== internals =====
  HttpClient http;
  Credentials creds;

  record Credentials(String user, String token) {}
  record Coord(String base, String groupId, String artifactId, boolean skipRemoteHashes) {}
  record PlanResult(List<DownloadTask> tasks, List<Path> mainFilesSeen) {}

  static final DateTimeFormatter RFC_1123 = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC);

  public static void main(String... args) {
    int ec = new CommandLine(new MavenMirror()).execute(args);
    System.exit(ec);
  }

  @Override
  public void run() {
    try {
      if (!repoBase.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*$")) {
        throw new IllegalArgumentException("--repo must be an absolute URL like https://host/path");
      }
      repoBase = repoBase.trim().replaceAll("/+$", "");

      List<Coord> coordinates = collectCoordinates();
      Files.createDirectories(dest);
      creds = resolveCreds();
      http = HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(timeoutSec))
          .followRedirects(HttpClient.Redirect.NORMAL)
          .build();

      if (verbose) System.out.println("Global repo base: " + repoBase);
      if (fast) System.out.println("[FAST] Trusting existing local files; skipping sidecar fetch/compute for present artifacts.");

      if (checkAccess) {
        int failures = checkAccessForCoordinates(coordinates);
        System.exit(failures == 0 ? 0 : 2);
        return;
      }

      List<DownloadTask> allTasks = new ArrayList<>();
      List<Path> allMainFilesTouchedOrExisting = new ArrayList<>();

      for (Coord c : coordinates) {
        System.out.println("==> Processing " + c.groupId + ":" + c.artifactId + " @ " + c.base + (c.skipRemoteHashes ? " [skip-remote-hashes]" : ""));
        PlanResult pr = planForCoordinate(c.base, c.groupId, c.artifactId, c.skipRemoteHashes);
        allTasks.addAll(pr.tasks());
        allMainFilesTouchedOrExisting.addAll(pr.mainFilesSeen());
      }

      Map<Path, DownloadTask> unique = new LinkedHashMap<>();
      for (DownloadTask t : allTasks) unique.putIfAbsent(t.out, t);
      List<DownloadTask> plan = new ArrayList<>(unique.values());
      System.out.printf("Planned %d download(s) across %d coordinate(s).%n", plan.size(), coordinates.size());

      if (dryRun) {
        plan.forEach(t -> System.out.println("[DRY-RUN] " + t.uri + " -> " + t.out));
        return;
      }

      ExecutorService pool = Executors.newFixedThreadPool(parallel);
      List<Future<Boolean>> results = new ArrayList<>();
      for (DownloadTask t : plan) results.add(pool.submit(() -> downloadWithRetries(t)));
      pool.shutdown();
      pool.awaitTermination(365, TimeUnit.DAYS);

      long ok=0, failed=0;
      for (Future<Boolean> f : results) {
        try { if (f.get()) ok++; else failed++; }
        catch (Exception e) { failed++; }
      }
      System.out.printf("Downloads finished. OK=%d, Failed=%d (skipped missing optional files are not counted as failures).%n", ok, failed);

      if (computeMissingHashes && !fast) {
        int created = computeMissingHashesFor(allMainFilesTouchedOrExisting, hashExts, verbose);
        System.out.printf("Checksum generation: created %d missing sidecar(s).%n", created);
      } else if (fast && verbose) {
        System.out.println("[FAST] Skipping local checksum generation pass.");
      }

      System.out.println("Done.");

    } catch (Exception e) {
      e.printStackTrace();
      System.exit(1);
    }
  }

  // -------- Planning per coordinate (with cache awareness) --------

  PlanResult planForCoordinate(String base, String groupId, String artifactId, boolean skipRemoteHashes) throws Exception {
    String gaPath = groupId.replace('.', '/') + "/" + artifactId;
    Path gaDir = dest.resolve(gaPath);
    Files.createDirectories(gaDir);

    List<DownloadTask> tasks = new ArrayList<>();
    List<Path> mainFilesSeen = new ArrayList<>();

    // GA-level metadata
    Path gaMetaPath = gaDir.resolve("maven-metadata.xml");
    URI gaMetaUrl = u(base, gaPath, "maven-metadata.xml");
    byte[] gaMeta = fetchMetadataPossiblyConditional(gaMetaPath, gaMetaUrl);
    if (gaMeta == null) {
      if (Files.exists(gaMetaPath)) {
        gaMeta = Files.readAllBytes(gaMetaPath);
        if (verbose) System.out.println("  Using local GA metadata (unchanged).");
      } else {
        System.err.println("ERROR: Could not obtain maven-metadata.xml for " + groupId + ":" + artifactId);
        return new PlanResult(List.of(), List.of());
      }
    } else {
      writeBytes(gaMeta, gaMetaPath);
      if (verbose) System.out.println("  Fetched fresh GA metadata.");
    }
    mainFilesSeen.add(gaMetaPath);
    if (!fast) addHashSidecars(tasks, gaMetaUrl.toString(), gaMetaPath, skipRemoteHashes);

    // Parse versions
    List<String> allVersions = parseVersions(gaMeta);
    if (onlyVersions != null && !onlyVersions.isEmpty()) {
      var set = new LinkedHashSet<>(onlyVersions);
      allVersions = allVersions.stream().filter(set::contains).toList();
    }

    int total = allVersions.size();
    long snaps = allVersions.stream().filter(v -> v.endsWith("SNAPSHOT")).count();
    long rels  = total - snaps;
    if (verbose) {
      System.out.printf("  parseVersions -> %d versions; sample=%s%n",
          total, allVersions.stream().limit(5).toList());
      System.out.printf("  Version breakdown: total=%d, snapshots=%d, releases=%d%n", total, snaps, rels);
      System.out.printf("  includeSnapshots=%s, includeReleases=%s%n", includeSnapshots, includeReleases);
    }

    if (includeSnapshots && includeReleases) {
      // keep all
    } else if (includeSnapshots && !includeReleases) {
      allVersions = allVersions.stream().filter(v -> v.endsWith("SNAPSHOT")).toList();
    } else if (!includeSnapshots && includeReleases) {
      allVersions = allVersions.stream().filter(v -> !v.endsWith("SNAPSHOT")).toList();
    } else {
      allVersions = List.of();
    }

    System.out.printf("  Discovered %d version(s)%s%n",
        allVersions.size(),
        (onlyVersions!=null && !onlyVersions.isEmpty()) ? " (filtered by --versions)" : "");

    // For each version
    for (String v : allVersions) {
      Path vDir = gaDir.resolve(v);
      Files.createDirectories(vDir);

      if (v.endsWith("SNAPSHOT")) {
        Path vMetaPath = vDir.resolve("maven-metadata.xml");
        URI vMetaUrl = u(base, gaPath, v, "maven-metadata.xml");
        byte[] vMeta = fetchMetadataPossiblyConditional(vMetaPath, vMetaUrl);
        if (vMeta == null) {
          if (Files.exists(vMetaPath)) {
            vMeta = Files.readAllBytes(vMetaPath);
            if (verbose) System.out.println("    Using local SNAPSHOT metadata for " + v);
          }
        } else {
          writeBytes(vMeta, vMetaPath);
          if (verbose) System.out.println("    Fetched fresh SNAPSHOT metadata for " + v);
        }

        if (vMeta != null) {
          mainFilesSeen.add(vMetaPath);
          if (!fast) addHashSidecars(tasks, vMetaUrl.toString(), vMetaPath, skipRemoteHashes);

          List<SnapshotEntry> snapsEntries = parseSnapshotEntries(vMeta);
          if (verbose) System.out.printf("    %s -> snapshot files: %d%n", v, snapsEntries.size());
          for (SnapshotEntry se : snapsEntries) {
            String stamped = se.value;
            String fileName = buildFileName(artifactId, stamped, se.classifier, se.extension);
            Path out = vDir.resolve(fileName);
            String remote = u(base, gaPath, v, fileName).toString();

            mainFilesSeen.add(out);
            if (!refresh && Files.exists(out)) {
              if (!fast) addHashSidecars(tasks, remote, out, skipRemoteHashes);
            } else {
              tasks.add(new DownloadTask(URI.create(remote), out));
              addHashSidecars(tasks, remote, out, skipRemoteHashes);
              if (includeSignatures) {
                Path asc = out.getParent().resolve(fileName + ".asc");
                String remoteAsc = remote + ".asc";
                if (!refresh && Files.exists(asc)) {
                  if (!fast) addHashSidecars(tasks, remoteAsc, asc, skipRemoteHashes);
                } else {
                  tasks.add(new DownloadTask(URI.create(remoteAsc), asc, true));
                  addHashSidecars(tasks, remoteAsc, asc, skipRemoteHashes);
                }
              }
            }
          }
        } else {
          // Best-effort POM
          String pomName = artifactId + "-" + v + ".pom";
          Path pomOut = vDir.resolve(pomName);
          String remotePom = u(base, gaPath, v, pomName).toString();
          mainFilesSeen.add(pomOut);
          if (!refresh && Files.exists(pomOut)) {
            if (!fast) addHashSidecars(tasks, remotePom, pomOut, skipRemoteHashes);
          } else {
            tasks.add(new DownloadTask(URI.create(remotePom), pomOut, true));
            addHashSidecars(tasks, remotePom, pomOut, skipRemoteHashes);
          }
          if (includeSignatures) {
            Path asc = pomOut.getParent().resolve(pomName + ".asc");
            String remoteAsc = remotePom + ".asc";
            if (!refresh && Files.exists(asc)) {
              if (!fast) addHashSidecars(tasks, remoteAsc, asc, skipRemoteHashes);
            } else {
              tasks.add(new DownloadTask(URI.create(remoteAsc), asc, true));
              addHashSidecars(tasks, remoteAsc, asc, skipRemoteHashes);
            }
          }
          if (verbose) System.out.printf("    %s -> no version-level metadata; using POM only (optional).%n", v);
        }
      } else {
        // Release
        for (String ext : releaseExts) {
          String baseName = artifactId + "-" + v + "." + ext;
          Path out = vDir.resolve(baseName);
          String remote = u(base, gaPath, v, baseName).toString();
          mainFilesSeen.add(out);
          if (!refresh && Files.exists(out)) {
            if (!fast) addHashSidecars(tasks, remote, out, skipRemoteHashes);
          } else {
            tasks.add(new DownloadTask(URI.create(remote), out));
            addHashSidecars(tasks, remote, out, skipRemoteHashes);
          }

          if (includeSignatures) {
            Path asc = out.getParent().resolve(baseName + ".asc");
            String remoteAsc = remote + ".asc";
            if (!refresh && Files.exists(asc)) {
              if (!fast) addHashSidecars(tasks, remoteAsc, asc, skipRemoteHashes);
            } else {
              tasks.add(new DownloadTask(URI.create(remoteAsc), asc, true));
              addHashSidecars(tasks, remoteAsc, asc, skipRemoteHashes);
            }
          }

          for (String c : extraClassifiers) {
            String name = artifactId + "-" + v + "-" + c + "." + ext;
            Path out2 = vDir.resolve(name);
            String remote2 = u(base, gaPath, v, name).toString();
            mainFilesSeen.add(out2);
            if (!refresh && Files.exists(out2)) {
              if (!fast) addHashSidecars(tasks, remote2, out2, skipRemoteHashes);
            } else {
              tasks.add(new DownloadTask(URI.create(remote2), out2, true));
              addHashSidecars(tasks, remote2, out2, skipRemoteHashes);
            }
            if (includeSignatures) {
              Path asc2 = out2.getParent().resolve(name + ".asc");
              String remoteAsc2 = remote2 + ".asc";
              if (!refresh && Files.exists(asc2)) {
                if (!fast) addHashSidecars(tasks, remoteAsc2, asc2, skipRemoteHashes);
              } else {
                tasks.add(new DownloadTask(URI.create(remoteAsc2), asc2, true));
                addHashSidecars(tasks, remoteAsc2, asc2, skipRemoteHashes);
              }
            }
          }
        }
      }
    }

    System.out.printf("  Planned %d download(s) for %s:%s%n", tasks.size(), groupId, artifactId);
    return new PlanResult(tasks, mainFilesSeen);
  }

  // -------- Conditional metadata fetch --------

  byte[] fetchMetadataPossiblyConditional(Path local, URI remote) throws Exception {
    if (refresh || !Files.exists(local)) {
      return fetchBytes(remote, true);
    }
    FileTime ft = Files.getLastModifiedTime(local);
    String ims = RFC_1123.format(ft.toInstant());
    HttpRequest.Builder b = HttpRequest.newBuilder(remote)
        .timeout(Duration.ofSeconds(timeoutSec))
        .header("Accept", "application/xml")
        .header("If-Modified-Since", ims);
    if (creds != null) b.header("Authorization", "Basic " + base64(creds.user + ":" + creds.token));
    HttpResponse<byte[]> resp = http.send(b.GET().build(), BodyHandlers.ofByteArray());
    int sc = resp.statusCode();
    if (sc == 200) return resp.body();
    if (sc == 304) { if (verbose) System.out.println("  304 Not Modified for " + remote); return null; }
    if (sc == 404) { if (verbose) System.out.println("  404 for " + remote + " (metadata)"); return null; }
    System.err.println("WARN: " + remote + " -> HTTP " + sc + " (using local if present)");
    return null;
  }

  // -------- Generic helpers --------

  Credentials resolveCreds() {
    String u = user != null ? user : System.getenv("USER");
    String t = token != null ? token : System.getenv("TOKEN");
    if (u != null && t != null) return new Credentials(u, t);
    return null;
  }

  List<Coord> collectCoordinates() throws IOException {
    List<Coord> coordinates = new ArrayList<>();

    // --ga (uses global base)
    if (gaList != null) {
      for (String s : gaList) {
        if (s == null || s.isBlank()) continue;
        for (String part : s.split(",")) {
          String trimmed = part.trim();
          if (trimmed.isBlank()) continue;
          String[] p = splitGA(trimmed);
          if (p == null) {
            System.err.println("WARN: skipping invalid --ga entry: " + trimmed);
            continue;
          }
          boolean skipHashes = !forceRemoteHashes && isGitHubPackagesBase(repoBase);
          coordinates.add(new Coord(repoBase, p[0], p[1], skipHashes));
        }
      }
    }

    // --gav-file (supports optional repo fragment or absolute URL)
    if (gavFile != null) {
      if (!Files.exists(gavFile)) throw new IllegalArgumentException("--gav-file not found: " + gavFile);
      for (String line : Files.readAllLines(gavFile, StandardCharsets.UTF_8)) {
        String l = line.trim();
        if (l.isEmpty() || l.startsWith("#") || l.startsWith("//")) continue;

        l = l.replaceAll("\\s*:\\s*", ":");

        String[] parts = l.split(":", 3);
        if (parts.length == 2) {
          String g = parts[0].trim();
          String a = parts[1].trim();
          if (g.isEmpty() || a.isEmpty()) {
            System.err.println("WARN: skipping invalid line (empty GA): " + line);
            continue;
          }
          boolean skipHashes = !forceRemoteHashes && isGitHubPackagesBase(repoBase);
          coordinates.add(new Coord(repoBase, g, a, skipHashes));
        } else if (parts.length == 3) {
          String fragOrUrl = parts[0].trim();
          String g = parts[1].trim();
          String a = parts[2].trim();
          if (g.isEmpty() || a.isEmpty()) {
            System.err.println("WARN: skipping invalid line (empty GA): " + line);
            continue;
          }
          String baseForThis;
          if (fragOrUrl.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*$")) {
            baseForThis = fragOrUrl.replaceAll("/+$", "");
          } else {
            baseForThis = u(repoBase, fragOrUrl).toString();
          }
          boolean skipHashes2 = !forceRemoteHashes && isGitHubPackagesBase(baseForThis);
          coordinates.add(new Coord(baseForThis, g, a, skipHashes2));
        } else {
          System.err.println("WARN: skipping invalid line (expected GA or FRAG:GA): " + line);
        }
      }
    }

    if (coordinates.isEmpty()) throw new IllegalArgumentException("Provide at least one coordinate via --ga or --gav-file.");
    return coordinates;
  }

  String[] splitGA(String s) {
    String[] p = s.replaceAll("\\s*:\\s*", ":").split(":");
    if (p.length != 2) return null;
    String g = p[0].trim(), a = p[1].trim();
    if (g.isEmpty() || a.isEmpty()) return null;
    return new String[]{g,a};
  }

  boolean isGitHubPackagesBase(String baseUrl) {
    try {
      return URI.create(baseUrl).getHost().equalsIgnoreCase("maven.pkg.github.com");
    } catch (Exception e) {
      return false;
    }
  }

  boolean isHashSidecarName(String filename) {
    String lower = filename.toLowerCase(Locale.ROOT);
    return lower.endsWith(".sha1") || lower.endsWith(".sha256")
        || lower.endsWith(".sha512") || lower.endsWith(".md5");
  }

  /** Safe URI join: keeps the scheme (://), trims extraneous slashes from parts, returns normalized URI. */
  URI u(String base, String... parts) {
    String b = base.replaceAll("/+$", "");
    String p = Arrays.stream(parts)
        .filter(Objects::nonNull)
        .map(s -> s.trim().replaceAll("^/+", "").replaceAll("/+$", ""))
        .filter(s -> !s.isEmpty())
        .collect(Collectors.joining("/"));
    String full = p.isEmpty() ? b : (b + "/" + p);
    return URI.create(full).normalize();
  }

  static class SnapshotEntry {
    final String value;      // stamped version
    final String classifier; // may be null
    final String extension;  // jar/pom/…
    SnapshotEntry(String v, String c, String e) { value=v; classifier=c; extension=e; }
  }

  List<String> parseVersions(byte[] metaXml) throws Exception {
    List<String> versions = parseVersionsXPath(metaXml);
    if (versions.isEmpty()) versions = parseVersionsRegex(metaXml);
    return versions;
  }

  List<String> parseVersionsXPath(byte[] metaXml) throws Exception {
    Document doc = parseXml(metaXml);
    XPath xp = XPathFactory.newInstance().newXPath();
    String expr = "/*[local-name()='metadata']/*[local-name()='versioning']/*[local-name()='versions']/*[local-name()='version']";
    NodeList nodes = (NodeList) xp.evaluate(expr, doc, XPathConstants.NODESET);
    List<String> vs = new ArrayList<>();
    for (int i=0;i<nodes.getLength();i++) {
      String v = nodes.item(i).getTextContent();
      if (v != null && !v.isBlank()) vs.add(v.trim());
    }
    return vs.stream().distinct().toList();
  }

  List<String> parseVersionsRegex(byte[] metaXml) {
    String s = new String(metaXml, StandardCharsets.UTF_8);
    var m = java.util.regex.Pattern
        .compile("<\\s*version\\s*>\\s*([^<\\s]+)\\s*<\\s*/\\s*version\\s*>", java.util.regex.Pattern.CASE_INSENSITIVE)
        .matcher(s);
    List<String> out = new ArrayList<>();
    while (m.find()) {
      String v = m.group(1).trim();
      if (!v.isBlank()) out.add(v);
    }
    return out.stream().distinct().toList();
  }

  List<SnapshotEntry> parseSnapshotEntries(byte[] metaXml) throws Exception {
    Document doc = parseXml(metaXml);
    XPath xp = XPathFactory.newInstance().newXPath();
    String expr = "/*[local-name()='metadata']/*[local-name()='versioning']/*[local-name()='snapshotVersions']/*[local-name()='snapshotVersion']";
    NodeList nodes = (NodeList) xp.evaluate(expr, doc, XPathConstants.NODESET);
    List<SnapshotEntry> out = new ArrayList<>();
    for (int i=0;i<nodes.getLength();i++) {
      Element el = (Element) nodes.item(i);
      String val = textNS(el, "value");
      String cls = textNS(el, "classifier");
      String ext = textNS(el, "extension");
      if (val!=null && ext!=null) out.add(new SnapshotEntry(val.trim(), cls==null?null:cls.trim(), ext.trim()));
    }
    return out;
  }

  String textNS(Element parent, String local) {
    NodeList nl = parent.getElementsByTagName(local);
    if (nl.getLength() > 0) return nl.item(0).getTextContent();
    for (int i=0;i<parent.getChildNodes().getLength();i++) {
      org.w3c.dom.Node n = parent.getChildNodes().item(i);
      if (n instanceof Element e && local.equals(e.getLocalName())) {
        return e.getTextContent();
      }
    }
    return null;
  }

  Document parseXml(byte[] bytes) throws Exception {
    DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
    f.setNamespaceAware(true);
    f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    f.setFeature("http://xml.org/sax/features/external-general-entities", false);
    f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
      return f.newDocumentBuilder().parse(in);
    }
  }

  String buildFileName(String artifactId, String version, String classifier, String ext) {
    String base = artifactId + "-" + version;
    if (classifier != null && !classifier.isBlank()) base += "-" + classifier;
    return base + "." + ext;
  }

  // Schedule hash downloads for a given remote artifact URL + local output, unless told to skip.
  // Also: never schedule hashes for files that are already .sha1/.sha256/.sha512/.md5.
  void addHashSidecars(List<DownloadTask> tasks, String remoteFileUrl, Path out, boolean skipRemote) {
    String name = out.getFileName().toString();
    if (isHashSidecarName(name)) return; // avoid .sha256.sha1 etc.
    if (skipRemote) return;              // we'll compute locally later
    for (String h : hashExts) {
      Path hOut = out.getParent().resolve(name + "." + h);
      if (!refresh && Files.exists(hOut)) continue;
      tasks.add(new DownloadTask(URI.create(remoteFileUrl + "." + h), hOut, true));
    }
  }

  // -------- Access check --------

  enum AccessStatus { OK, MISSING, DENIED, ERROR }
  record AccessResult(Coord coord, URI uri, AccessStatus status, int code, String message) {}

  int checkAccessForCoordinates(List<Coord> coordinates) {
    System.out.printf("Access check: probing %d coordinate(s) with %s...%n",
        coordinates.size(), creds != null ? "credentials" : "no credentials");

    ExecutorService pool = Executors.newFixedThreadPool(parallel);
    List<Future<AccessResult>> futures = new ArrayList<>();
    for (Coord c : coordinates) {
      String gaPath = c.groupId.replace('.', '/') + "/" + c.artifactId;
      URI uri = u(c.base, gaPath, "maven-metadata.xml");
      futures.add(pool.submit(() -> probeAccess(c, uri)));
    }
    pool.shutdown();
    try { pool.awaitTermination(10, TimeUnit.MINUTES); }
    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }

    int ok = 0, missing = 0, denied = 0, errors = 0;
    for (Future<AccessResult> f : futures) {
      AccessResult r;
      try { r = f.get(); }
      catch (Exception e) { errors++; System.err.println("ERROR: " + e.getMessage()); continue; }
      switch (r.status) {
        case OK -> {
          ok++;
          System.out.printf("  OK     [%d] %s:%s @ %s%n", r.code, r.coord.groupId, r.coord.artifactId, r.coord.base);
        }
        case MISSING -> {
          missing++;
          System.out.printf("  MISS   [%d] %s:%s @ %s (auth ok, no metadata)%n",
              r.code, r.coord.groupId, r.coord.artifactId, r.coord.base);
        }
        case DENIED -> {
          denied++;
          System.err.printf("  DENY   [%d] %s:%s @ %s%n", r.code, r.coord.groupId, r.coord.artifactId, r.coord.base);
        }
        case ERROR -> {
          errors++;
          System.err.printf("  ERROR  %s:%s @ %s : %s%n",
              r.coord.groupId, r.coord.artifactId, r.coord.base, r.message);
        }
      }
    }
    System.out.printf("Access check summary: OK=%d, MISSING=%d, DENIED=%d, ERROR=%d (total=%d)%n",
        ok, missing, denied, errors, coordinates.size());
    return denied + errors;
  }

  AccessResult probeAccess(Coord c, URI uri) {
    try {
      int sc = sendProbe(uri, "HEAD");
      if (sc == 405 || sc == 501) sc = sendProbe(uri, "GET");
      if (sc == 200 || sc == 304) return new AccessResult(c, uri, AccessStatus.OK, sc, null);
      if (sc == 404) return new AccessResult(c, uri, AccessStatus.MISSING, sc, null);
      if (sc == 401 || sc == 403) return new AccessResult(c, uri, AccessStatus.DENIED, sc, null);
      return new AccessResult(c, uri, AccessStatus.ERROR, sc, "HTTP " + sc);
    } catch (Exception e) {
      return new AccessResult(c, uri, AccessStatus.ERROR, -1, e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  int sendProbe(URI uri, String method) throws IOException, InterruptedException {
    HttpRequest.Builder b = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(timeoutSec))
        .header("Accept", "*/*")
        .method(method, HttpRequest.BodyPublishers.noBody());
    if (creds != null) b.header("Authorization", "Basic " + base64(creds.user + ":" + creds.token));
    HttpResponse<Void> resp = http.send(b.build(), BodyHandlers.discarding());
    return resp.statusCode();
  }

  byte[] fetchBytes(URI uri, boolean warnOn404) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(timeoutSec))
        .header("Accept", "application/xml,application/octet-stream,*/*");
    if (creds != null) b.header("Authorization", "Basic " + base64(creds.user + ":" + creds.token));
    HttpResponse<byte[]> resp = http.send(b.GET().build(), BodyHandlers.ofByteArray());
    if (resp.statusCode()==200) return resp.body();
    if (warnOn404 || (resp.statusCode()!=404)) {
      System.err.printf("WARN: %s -> HTTP %d%n", uri, resp.statusCode());
    }
    return null;
  }

  boolean downloadWithRetries(DownloadTask t) {
    int attempt = 0;
    while (true) {
      attempt++;
      try {
        return downloadOnce(t);
      } catch (IOException | InterruptedException e) {
        if (attempt > retries) {
          System.err.printf("FAIL: %s (%s)%n", t.uri, e.getMessage());
          return false;
        }
        sleep(backoffMillis(attempt));
      }
    }
  }

  boolean downloadOnce(DownloadTask t) throws IOException, InterruptedException {
    if (!refresh && Files.exists(t.out)) return true;

    HttpRequest.Builder b = HttpRequest.newBuilder(t.uri)
        .timeout(Duration.ofSeconds(timeoutSec))
        .header("Accept", "*/*");
    if (creds != null) b.header("Authorization", "Basic " + base64(creds.user + ":" + creds.token));

    HttpResponse<InputStream> resp = http.send(b.GET().build(), BodyHandlers.ofInputStream());
    int sc = resp.statusCode();
    if (sc == 200) {
      Files.createDirectories(t.out.getParent());
      try (InputStream in = resp.body()) {
        Files.copy(in, t.out, StandardCopyOption.REPLACE_EXISTING);
      }
      if (verbose) System.out.println("OK  : " + t.uri + " -> " + t.out);
      String lm = resp.headers().firstValue("Last-Modified").orElse(null);
      if (lm != null) {
        try {
          Instant ts = ZonedDateTime.parse(lm, RFC_1123).toInstant();
          Files.setLastModifiedTime(t.out, FileTime.from(ts));
        } catch (Exception ignore) {}
      }
      return true;
    } else if (sc == 404) {
      if (t.optional) {
        if (verbose) System.out.println("MISS: " + t.uri + " (optional)");
        return true;
      } else {
        System.err.println("404 : " + t.uri);
        return false;
      }
    } else if (sc == 429 || (sc >= 500 && sc <= 599)) {
      throw new IOException("HTTP " + sc);
    } else {
      System.err.println("ERR : " + t.uri + " -> HTTP " + sc);
      return false;
    }
  }

  static String base64(String s) {
    return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
  }

  void writeBytes(byte[] data, Path out) throws IOException {
    if (dryRun) {
      System.out.println("[DRY-RUN] Write " + out);
      return;
    }
    Files.createDirectories(out.getParent());
    Files.write(out, data);
  }

  static void sleep(long ms) {
    try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
  }

  static long backoffMillis(int attempt) {
    long base = 500L * (1L << Math.min(attempt-1, 6));
    long jitter = ThreadLocalRandom.current().nextLong(0, 250);
    return Math.min(15_000, base + jitter);
  }

  static class DownloadTask {
    final URI uri; final Path out; final boolean optional;
    DownloadTask(URI uri, Path out) { this(uri, out, false); }
    DownloadTask(URI uri, Path out, boolean optional) { this.uri=uri; this.out=out; this.optional=optional; }
  }

  // -------- Checksum generation --------

  int computeMissingHashesFor(List<Path> mainFiles, List<String> hashSuffixes, boolean verbose) throws IOException {
    Set<Path> mains = new LinkedHashSet<>();
    Set<String> hashDots = new HashSet<>();
    for (String h : hashSuffixes) hashDots.add("." + h);

    for (Path p : mainFiles) {
      if (p == null) continue;
      if (!Files.exists(p)) continue;
      String name = p.getFileName().toString();
      boolean isHash = hashDots.stream().anyMatch(name::endsWith);
      if (!isHash) mains.add(p);
    }

    int created = 0;
    for (Path p : mains) {
      for (String h : hashSuffixes) {
        Path sidecar = p.getParent().resolve(p.getFileName().toString() + "." + h);
        if (Files.exists(sidecar)) continue;
        String algo = algoFor(h);
        if (algo == null) continue;
        String hex = hashFileHex(p, algo);
        Files.writeString(sidecar, hex + "\n", StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        if (verbose) System.out.println("HASH: wrote " + sidecar + " (" + algo + ")");
        created++;
      }
    }
    return created;
  }

  String algoFor(String suffix) {
    return switch (suffix.toLowerCase(Locale.ROOT)) {
      case "sha1"   -> "SHA-1";
      case "md5"    -> "MD5";
      case "sha256" -> "SHA-256";
      case "sha512" -> "SHA-512";
      default -> null;
    };
  }

  String hashFileHex(Path p, String algo) throws IOException {
    try (InputStream in = Files.newInputStream(p);
         DigestInputStream dis = new DigestInputStream(in, MessageDigest.getInstance(algo))) {
      byte[] buf = new byte[8192];
      while (dis.read(buf) != -1) {}
      byte[] digest = dis.getMessageDigest().digest();
      StringBuilder sb = new StringBuilder(digest.length * 2);
      for (byte b : digest) sb.append(String.format("%02x", b));
      return sb.toString();
    } catch (Exception e) {
      throw new IOException("Failed to hash " + p + " with " + algo, e);
    }
  }
}

