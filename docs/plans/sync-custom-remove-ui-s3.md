# Plan: (1) sync code `kyuubi-custom` → `ssa-kyuubi`, (2) remove the Kyuubi Web UI, (3) add S3/AWS libraries to the server image

Status: **done** for all 3 parts (Part 3 through `kyuubi-assembly/pom.xml`, no `curl` in the Dockerfile; uses `hadoop-aws` 3.3.4 / `aws-java-sdk-bundle` 1.12.262 to match `hadoop.version`). Executed by: AI agent. Target repo: `ssa-kyuubi` (branch `dev_redunce`).
Source repo is **read-only**: `/home/j3rrytran/Documents/trungtm_VT/kyuubi-custom` (branch `notebook`).
The inventory in this plan was taken on 2026-10-22; before starting, the agent reruns the `diff` commands in each section.

`.gitattributes`, `.gitignore`, `build/dist`, `pom.xml` were already committed by the project owner; the agent **may edit**
these files per the plan.

Three independent parts, done in order 1 → 2 → 3, one commit per part.

---

## Part 1. Sync code from `kyuubi-custom`

### 1.1 Principles

`kyuubi-custom` is the source of the image running in production, but `ssa-kyuubi` is **intentionally** different in many places
(notebook removed, K8s utils added, build changes). So **do not copy the whole directory**; copy by the list below.
For any file not in the list, keep the `ssa-kyuubi` version.

The two repos have **no common commit**, so do not use `git merge`/`cherry-pick`; use `cp` file by file, then
check with `diff`.

### 1.2 COPY list (source → target, same path)

**C0 (do first).** `.gitignore` is now anchored (`/dist/`, `/logs/`, `/metrics/`), so 15 source files
that used to be swallowed now show up as untracked. The agent only checks (the project owner runs `git add`) the paths below; `diff -r` with `kyuubi-custom`
must be empty: `kyuubi-metrics/src/main/`, `kyuubi-metrics/src/test/scala/`,
`kyuubi-hive-jdbc/src/main/java/org/apache/kyuubi/jdbc/hive/logs/`,
`kyuubi-hive-beeline/src/main/java/org/apache/hive/beeline/logs/`. Only
`kyuubi-server/src/main/resources/dist/` is **not added** (Part 2a deletes it).

| # | File / directory | What differs | Notes |
|---|---|---|---|
| C1 | `kyuubi-common/src/main/scala/org/apache/kyuubi/service/authentication/AuthMethods.scala` | adds `OIDC` | **Required**: fixes REST `Basic` failing with 500 on `ssa` (`BasicAuthenticationHandler.scala:83` calls `AuthMethods.withName("OIDC")`), and is a prerequisite of the Thrift binary plan |
| C2 | `kyuubi-common/src/main/scala/org/apache/kyuubi/service/authentication/AuthenticationProviderFactory.scala` | 2 `case AuthMethods.OIDC` | Required, goes with C1 |
| C3 | `kyuubi-common/src/test/scala/org/apache/kyuubi/service/authentication/KyuubiAuthenticationFactorySuite.scala` | 2 lines | |
| C4 | `kyuubi-common/src/test/scala/org/apache/kyuubi/config/KyuubiConfSuite.scala` | 1 line | |
| C5 | `extensions/server/kyuubi-oidc-auth/src/main/scala/org/apache/kyuubi/auth/oidc/*.scala` (2 files) + `src/test/.../JwtTokenAuthenticationProviderSuite.scala` | scaladoc + import position | Docs/cosmetic only; copy so the two repos match. The module `pom.xml` only differs in the license header: do **not** copy |
| C6 | `kyuubi-hive-jdbc/src/main/java/org/apache/kyuubi/jdbc/hive/auth/oidc/` (whole directory, 15 files) + `src/test/.../auth/oidc/OidcClientTest.java` | javadoc, 1-18 lines/file | Copy the whole directory. After that, `diff -r` of the two directories must be empty |
| C7 | `kyuubi-hive-jdbc/src/main/java/org/apache/kyuubi/jdbc/hive/KyuubiConnection.java` | 11 lines of javadoc | |
| C8 | `externals/kyuubi-spark-sql-engine/src/main/resources/python/execute_python.py` | **behavior differs**, see 1.4 | Copy from custom as requested; read 1.4 first |
| C9 | `externals/kyuubi-spark-sql-engine/src/main/scala/org/apache/kyuubi/engine/spark/operation/ExecutePython.scala` | 5 lines of comments | |
| C10 | `docs/requirements.txt` | only in custom | For building docs |
| C11 | `docs/Add Function/*.md` (4 files: `add_oicd.md`, `comment.md`, `OIDC_SSO_DEPLOYMENT.md`, `OIDC_SSO_FEASIBILITY_AND_DESIGN.md`) | only in custom | OIDC design docs; copy into `docs/plans/oidc/` (do not keep the directory name with a space). `<exclude>docs/plans/**/*.md</exclude>` is already in RAT, so `pom.xml` does not need changes |

### 1.3 Manual MERGE list (do not overwrite)

| # | File | Take from custom | Keep from ssa |
|---|---|---|---|
| M1 | `.rat-excludes` | 3 comment blocks + entries `dist/**`, docker context, build scripts (lines 36-37, 61, 64, 66 on the custom side) | 5 entries `kyuubi-oidc-auth/**`, `RangerServiceProfile*`, `jdbc/hive/auth/oidc/**` (lines 64-68 on the ssa side). Result = union of both |
| M2 | `pom.xml` | property `<maven.project.sourceRoots.warningsDisabled>true</...>` (lines 119-124 on the custom side) | everything else: spotless `<excludes>` for oidc, `docs/security/**` in RAT. Do **not** take `docs/Add Function/**` because C11 changes the directory |

### 1.4 `execute_python.py`: behavior differences to know before copying

| Behavior | custom (will be copied) | ssa (current) |
|---|---|---|
| `%pip list` | **not supported**, only `%pip install` | supported |
| `kyuubi-session-pip` on `sys.path` | handled elsewhere ("already imported, no need to patch sys.path") | inserted explicitly after `_pip_target_dir` |
| Import order of `kyuubi_util` / `ast.Module` | after `sys.path` is prepared | top of file |

Because the production engine image runs the custom version, copying custom brings `ssa` back to the behavior that is running now. The only
effect users see: `%pip list` is gone. Write this line in the commit message. After copying, run
`PySparkTests` (`build/mvn -pl externals/kyuubi-spark-sql-engine test -DwildcardSuites=org.apache.kyuubi.engine.spark.PySparkTests`
or the equivalent suite in `kyuubi-server`).

### 1.5 KEEP `ssa` list (never copy from custom)

`docker/Dockerfile`, `docker/python-for-notebook/Dockerfile.spark-py310`, `bin/build-spark-image.sh`,
`bin/docker-image-tool.sh` (ssa only differs in comments), `build/dist`, `charts/kyuubi/values.yaml` (ssa has
fuller RBAC), `.gitignore`, `.gitattributes`, `AGENTS.md`, `README.md`,
`kyuubi-common/.../KyuubiConf.scala` (ssa has `ENGINE_FORCE_EXIT_ON_STOP`),
`kyuubi-server/.../util/KubernetesUtils.scala` (ssa has in-cluster namespace/SA),
`kyuubi-server/.../engine/spark/SparkProcessBuilder.scala`, all of `kyuubi-server/src/main/scala/.../server/api/**`,
`http/authentication/AuthenticationFilter.scala`, `KyuubiRestFrontendService.scala`,
`src/test/.../AllKyuubiConfiguration.scala`, `docs/configuration/settings.md` (generated file, regenerate with
`dev/gen/gen_all_config_docs.sh` when done), `docs/security/index.rst`.

**Do not copy** anything with "notebook" or "editor" in the path, and do not copy `kyuubi-server/web-ui`
(Part 2 removes it).

### 1.6 Checks after Part 1

```bash
for f in <C1..C9>; do diff kyuubi-custom/$f ssa-kyuubi/$f; done        # empty
diff -r kyuubi-custom/kyuubi-hive-jdbc/src/main/java/org/apache/kyuubi/jdbc/hive/auth/oidc ssa-kyuubi/...  # empty
build/mvn -pl kyuubi-common,kyuubi-hive-jdbc,extensions/server/kyuubi-oidc-auth -am test   # green
grep -rn "notebook" --include=*.scala --include=*.java --include=*.py kyuubi-server/src kyuubi-hive-jdbc/src | grep -vi "PySparkTests\|python magic"   # empty
```

---

## Part 2. Remove the Kyuubi Web UI

### 2.1 Scope

Remove the **web interface** (the Vue SPA under `kyuubi-server/web-ui`) and everything that exists only to serve it. **Keep**
the REST API `/api/v1/**`, Swagger (`/api/v1/openapi`), Thrift. Do not copy code or web-ui build steps from
`kyuubi-custom`.

The OIDC BFF is a **REST backend**, not a frontend: **keep** all of it. Part 2b only fixes the places where the BFF points to the removed Web UI.

### 2.2 Task 2a: remove the UI (do now)

| # | Where | What to do |
|---|---|---|
| U1 | `kyuubi-server/web-ui/` | Delete the whole directory with `rm -rf` (do not use `git rm`; the project owner stages it) |
| U2 | `kyuubi-server/pom.xml:450-490` | Delete the `frontend-maven-plugin` plugin (3 executions that use `${webui.skip}`) |
| U3 | `pom.xml:2198-2203` profile `web-ui`, property `webui.skip` (find with `grep -n webui.skip pom.xml`), `node.version`/`pnpm.version` (lines 226-227) if nothing else uses them | Delete |
| U4 | `build/dist` | Delete `ENABLE_WEBUI`, the `--web-ui` flag (lines 34, 47, 52, 72-73), `-Pweb-ui` (214-215), `mkdir web-ui` (278), the dist copy (369-371). Line numbers may have shifted after the latest commit; find them with `grep -n -i webui build/dist` |
| U5 | `docker/Dockerfile:57` | Delete `COPY web-ui ${KYUUBI_HOME}/web-ui` |
| U6 | `kyuubi-server/.../KyuubiRestFrontendService.scala` | Delete `proxyHandler` + `getEngineUIProxyHandler` (lines 126-127), the block `if (conf.get(FRONTEND_REST_UI_ENABLED)) installWebUI()` (128-130), the function `installWebUI` (132-~150), and the imports `FRONTEND_REST_UI_ENABLED`, `JettyUtils`, `ErrorPageErrorHandler` if no longer used |
| U7 | `kyuubi-server/.../api/v1/ApiRootResource.scala` | Delete `getEngineUIProxyHandler`; delete the file `server/api/EngineUIProxyServlet.scala`; delete the `FRONTEND_REST_PROXY_JETTY_CLIENT_*` confs from `KyuubiConf` (lines 605-650) **only if** `grep` finds no more usages |
| U8 | `kyuubi-server/src/main/resources/dist/index.html` | Delete (placeholder for the `"dist"` static handler). **Keep** the `/dist/` rule in `.gitignore` (it blocks the `build/dist` output at the repo root, not related to this file) |
| U9 | `kyuubi-common/.../KyuubiConf.scala` `FRONTEND_REST_UI_ENABLED` (line 667) | Keep the entry, add it to the `deprecatedConfigs` list with the message "Web UI has been removed; this key has no effect". Do not delete it, so old configs do not cause errors |
| U10 | `.rat-excludes:50-51` (`**/web-ui/dist/**`, `**/web-ui/coverage/**`) | Delete |
| U11 | `AGENTS.md` section "### Web UI" (and the sentence about BFF/`KYUUBI_SESSION` if doing 2b); `README.md` the `--web-ui` flag in the `build/dist` command | Update |
| U12 | `kyuubi-server/src/test/scala/org/apache/kyuubi/server/ui/JettyUtilsSuite.scala` | Keep if it only tests generic `JettyUtils`; fix the static `/ui` test part if any |
| U13 | `dev/reformat`, `.gitattributes`, `.dockerignore` | `grep -n web-ui` → currently nothing; confirm again |

Check 2a:

```bash
grep -rn "web-ui\|/ui\b\|installWebUI\|EngineUIProxy\|FRONTEND_REST_UI_ENABLED" --include=*.scala --include=*.xml --include=Dockerfile* --include=*.sh . | grep -v "deprecatedConfigs\|docs/plans"   # empty
build/mvn -pl kyuubi-server -am -DskipTests package      # green, no more pnpm step
./build/dist --tgz --spark-provided --flink-provided --hive-provided -Dspark.version=3.5.5 -Dhive.version=3.1.3   # no more --web-ui
# container from the new image:
curl -s localhost:10099/            # 404 (no more /ui redirect)
curl -s localhost:10099/api/v1/ping # pong (after auth)
curl -s localhost:10099/api/v1/openapi | head -c 100   # swagger still there
```

### 2.3 Task 2b: keep the OIDC BFF in the REST backend, remove its dependency on the Web UI

**Keep as is, do not delete**:

- REST endpoints `GET /api/v1/authentication/config`, `GET /api/v1/authentication/login`,
  `GET /api/v1/authentication/callback`, `POST /api/v1/authentication/logout`.
- Package `kyuubi-server/.../server/http/authentication/oidc/` (`OidcBffService`, `OidcSessionStore`,
  `TokenEndpointClient`, `OidcBffUtils`, `OidcBffConf`) and its 3 test suites.
- The `KYUUBI_SESSION` cookie branch in `AuthenticationFilter`. Reason: the cookie is only a key that points to a
  server-side session; that session holds the Keycloak token and refreshes through Keycloak. Without this branch, BFF login
  no longer works. `AuthenticationFilter` is also used by `ThriftHttpServlet`, so **do not change** anything
  in the filter in this plan.
- The Keycloak client `kyuubi` (confidential) and the redirect URI
  `http://<IP>:<port REST>/api/v1/authentication/callback`: **keep**, it is still the REST IP:port.

**Must fix** (because they point to `/ui`, which was removed in 2a; if left, users are sent to a 404):

| # | Where | Current | Change to |
|---|---|---|---|
| B1 | `OidcBffUtils.scala:34` `DEFAULT_REDIRECT_PATH` | `"/ui/overview"` | read from the new key `kyuubi.authentication.oidc.post.login.redirect` (read raw with `conf.getOption`, per the fork principle); if not set, return `/api/v1/authentication/config` so the client sees `authenticated=true` |
| B2 | `ApiRootResource.scala:157` `postLogoutRedirect` | `${origin}/ui` | new key `kyuubi.authentication.oidc.post.logout.redirect`; if not set, `${origin}/api/v1/authentication/config` |
| B3 | `OidcBffUtils.sanitizeRedirectPath` | only accepts local paths | keep the rule; B1/B2 are local paths or URLs declared in config (not taken from the query) |
| B4 | `authenticationConfig` | returns issuer, clientId, scope, flow, authenticated, username | **add** `thrift: { host, port }` (from `kyuubi.frontend.advertised.host` or the bind host, and `kyuubi.frontend.thrift.binary.bind.port`) so the client knows where to connect for Thrift binary. Do not change old fields |
| B5 | Tests | | update suites that assert `/ui`; add cases for B1/B2 with and without the key |
| B6 | `docs/security/oidc.md` | | document the two new keys and that the Web UI was removed |

**Relation to Thrift binary**: the BFF does not give a token to the client (the token stays on the server side, the client only has
the cookie), while Thrift binary needs the client to hold the token as `password` (`thrift-binary-oidc.md`). The two paths are
independent: the BFF serves HTTP clients on the same origin as REST; Thrift binary uses a token taken directly from Keycloak
(`client_credentials` for dbt, or PKCE through a public client if later there is an interactive client that needs
Thrift). This plan does not add a public client.

Check 2b:

```bash
curl -s <rest>/api/v1/authentication/config | jq .   # has thrift.port, no secret
# Log in through the browser: <rest>/api/v1/authentication/login -> Keycloak -> callback
#   -> ends at the B1 URL (not /ui), cookie KYUUBI_SESSION is set
curl -s -b "KYUUBI_SESSION=<cookie>" <rest>/api/v1/sessions   # 200 with cookie
grep -rn '"/ui' --include=*.scala kyuubi-server/src/main      # empty
```

R1–R3 and R5 of `thrift-binary-oidc.md` still pass. R4 changes to: after BFF login, calling REST with the cookie
succeeds (the Web UI is no longer there to check).

---

## Part 3. S3/AWS libraries for the **Kyuubi server** image

### 3.1 Current state and reason

- The **Spark** image (`Dockerfile.spark-py310`, the new name after the Python update on 2026-11-19) already downloads `hadoop-aws-3.3.4`, `aws-java-sdk-bundle-1.12.262`,
  `iceberg-aws-bundle-1.10.0` → the engine reads/writes S3 normally. **Nothing is missing here.**
- The **Kyuubi server** image (`docker/Dockerfile`) only downloads `mysql-connector-j`. The server JVM classpath
  (`/opt/kyuubi/jars`) has no `hadoop-aws`, so any `s3a://` operation **done by the server itself**
  (resource upload of the batch API `kyuubi.batch.resource.upload.path`, engine main resource on S3,
  any future store that reads S3 with `KyuubiServer.getHadoopConf`) fails with `ClassNotFoundException:
  org.apache.hadoop.fs.s3a.S3AFileSystem`. Spark in `/opt/spark` (mounted from an initContainer) does not help
  because the server does not load Spark jars into its own classpath.
- The production chart already passes `AWS_ACCESS_KEY_ID`/`AWS_SECRET_ACCESS_KEY`/`AWS_ENDPOINT_URL*` to the
  server container (`product-implement.md`), which means the server is meant to touch S3.

### 3.2 The version must match the **server's Hadoop**, not Spark's

The server depends on `hadoop-client-api/runtime` **3.3.6** (`pom.xml:159`), while the Spark image uses Hadoop
3.3.4. `hadoop-aws` must have the same version as `hadoop-client-runtime` on the classpath, otherwise there is a
`NoSuchMethodError` at runtime.

| Jar | Version | Reason |
|---|---|---|
| `org.apache.hadoop:hadoop-aws` | **3.3.6** | = the server's `hadoop.version` |
| `com.amazonaws:aws-java-sdk-bundle` | **1.12.367** | the version Hadoop 3.3.6 pins in the POM of `hadoop-aws` 3.3.6 (check again with `mvn dependency:tree` before finalizing) |

Do not add `iceberg-aws-bundle`: the server does not run Iceberg.

### 3.3 How: add to `docker/Dockerfile`, right after the `mysql-connector-j` block

```dockerfile
ARG MAVEN_MIRROR=https://repo1.maven.org/maven2
ARG INCLUDE_AWS=true
ARG HADOOP_AWS_VERSION=3.3.6
ARG AWS_SDK_BUNDLE_VERSION=1.12.367
RUN if [ "${INCLUDE_AWS}" = "true" ]; then \
      curl -fSL -o ${KYUUBI_HOME}/jars/hadoop-aws-${HADOOP_AWS_VERSION}.jar \
        ${MAVEN_MIRROR}/org/apache/hadoop/hadoop-aws/${HADOOP_AWS_VERSION}/hadoop-aws-${HADOOP_AWS_VERSION}.jar && \
      curl -fSL -o ${KYUUBI_HOME}/jars/aws-java-sdk-bundle-${AWS_SDK_BUNDLE_VERSION}.jar \
        ${MAVEN_MIRROR}/com/amazonaws/aws-java-sdk-bundle/${AWS_SDK_BUNDLE_VERSION}/aws-java-sdk-bundle-${AWS_SDK_BUNDLE_VERSION}.jar ; \
    fi
```

- `MAVEN_MIRROR` is for pointing to an internal Nexus (the environment uses Nexus for pip; Maven Central may be
  blocked). Pass it through `docker-image-tool.sh -b MAVEN_MIRROR=http://<nexus>/repository/maven-public`.
- `INCLUDE_AWS=false` for images that do not need S3.
- Add `sha256sum -c` for the two jars (take the checksum from Maven Central `.sha256`) so the build does not silently accept
  a broken jar.
- `README.md`: add the two build-args to the build command example.

Alternative (not chosen): add the `hadoop-aws` dependency to `kyuubi-server/pom.xml` through a profile.
Not chosen because it makes `build/dist` ~280 MB heavier for every dist user, and the server image is the only place that needs it.

### 3.4 Checks

```bash
docker run --rm <image> ls /opt/kyuubi/jars | grep -E "hadoop-aws|aws-java-sdk-bundle"
docker run --rm <image> bash -c 'java -cp "/opt/kyuubi/jars/*" org.apache.hadoop.fs.s3a.S3AFileSystem 2>&1 | head -1'
#   expected: not ClassNotFoundException (a "no main method" error is acceptable)
# On a test cluster: enable kyuubi.batch.resource.upload.path=s3a://<bucket>/kyuubi-upload,
# POST /api/v1/batches with a resource upload → the object appears in the bucket.
```

---

## Order and done criteria

| Step | Task | Done when |
|---|---|---|
| 1 | Part 1 (C0–C11, M1, M2) | 1.6 passes; suggested message "Sync OIDC core/jdbc/engine sources from kyuubi-custom" |
| 2 | Part 2a (U1–U13) | check 2.2 passes; suggested message "Remove Kyuubi Web UI" |
| 3 | Part 2b | check 2.3 passes; suggested message "Point OIDC BFF redirects away from removed Web UI" |
| 4 | Part 3 | 3.4 passes; suggested message "Add hadoop-aws to server image" |
| 5 | `dev/gen/gen_all_config_docs.sh` regenerates `settings.md`; `dev/reformat` | no unexpected diff left |

Commit messages end with:

```
Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>
```
