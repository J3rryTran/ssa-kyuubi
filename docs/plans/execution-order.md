# Execution order for the AI agent

> Status: **done.** All steps of SYNC and THRIFT are in the code. OIDC docs: `docs/security/oidc.md`.

Merges two plans: `sync-custom-remove-ui-s3.md` (short name **SYNC**) and `thrift-binary-oidc.md` (short name
**THRIFT**). Work **in the exact order**; a step only starts when the "Done when" of the
previous step is met. If something does not match the plan → stop, write it in `docs/plans/execution-notes.md`, and report.

Repo: `ssa-kyuubi`, branch `dev_redunce`.

**Git is handled only by the project owner.** The agent does **not** run `git add`, `commit`, `push`, `pull`, `checkout`,
`stash`, `reset`, `rm` (use plain `rm`/file delete instead of `git rm`). The agent only edits files in the working tree
and may use **read-only** git commands (`status`, `diff`, `log`, `show`). The "Commit" column below is a **suggested
message** for the project owner to commit after reviewing the diff.

| Step | Task | Follow | Done when | Suggested commit message |
|---|---|---|---|---|
| 1 | Check that the 14 source files once swallowed by `.gitignore` are on disk and no longer ignored (the project owner runs `git add`; `resources/dist/` not included) | SYNC 1.2 C0 | `diff -r` with `kyuubi-custom` is empty; `build/mvn -pl kyuubi-metrics,kyuubi-hive-jdbc -am -DskipTests compile` is green | `Track source packages previously hidden by .gitignore` |
| 2 | Port the OIDC core: `AuthMethods`, `AuthenticationProviderFactory` + 2 tests | SYNC C1–C4 (= THRIFT 1.1, do it only once) | `diff` of the 4 files is empty; `KyuubiAuthenticationFactorySuite` is green | `Add OIDC to AuthMethods (port from kyuubi-custom)` |
| 3 | Copy the rest from custom + merge by hand | SYNC C5–C11, M1, M2, check 1.6 | 1.6 passes; `PySparkTests` is green | `Sync OIDC extension, JDBC client and engine worker from kyuubi-custom` |
| 4 | Remove the Web UI | SYNC 2a (U1–U13) | check 2.2 passes; `build/dist` no longer has `--web-ui` | `Remove Kyuubi Web UI` |
| 5 | Keep the BFF, fix the `/ui` redirect, `authentication/config` also returns `thrift` | SYNC 2b (B1–B6) | check 2.3 passes | `Point OIDC BFF redirects away from removed Web UI` |
| 6 | JWT-as-password provider + suite with 5 cases | THRIFT 1.2 | `build/mvn -pl extensions/server/kyuubi-oidc-auth test` is green | `Accept OIDC access token as SASL password for Thrift binary` |
| 7 | Add `hadoop-aws` + `aws-java-sdk-bundle` to `docker/Dockerfile` | SYNC Part 3 (only edit the Dockerfile) | `docker/Dockerfile` has 2 build-args + `sha256sum -c`; no build needed | `Add hadoop-aws to server image` |
| 8 | Regenerate the config docs, format | `dev/gen/gen_all_config_docs.sh`, `dev/reformat` | no unexpected diff left; scalastyle is green | `Regenerate settings.md` |

**Scope: only write and edit code.** Do not write docs (`docs/client/`, `docs/security/`, `AGENTS.md`,
`README.md`, `product-implement.md`), do not build dist/image, do not deploy, do not touch Keycloak.
The project owner builds and runs things.

Step 8 is still done because `settings.md` is a generated file: `AllKyuubiConfiguration` will fail if it does not match
`KyuubiConf`.

## End: print run instructions to the terminal (do not write a file)

After step 8, the agent **prints to the terminal** (does not create a doc file) a block of instructions with:

1. The list of files changed in each step (`git status --short`), with a suggested commit message for each group.
2. The commands to build dist and image that the project owner will run (per the current README).
3. The Kyuubi config to add: `kyuubi.frontend.protocols` includes `THRIFT_BINARY`;
   `kyuubi.authentication.custom.class=org.apache.kyuubi.auth.oidc.JwtPasswordAuthenticationProvider`;
   the two new redirect keys from step 5 (if you want to change the defaults).
4. Quick check commands after it runs, each with the expected result:
   - `curl -s <rest>/api/v1/authentication/config | jq .` → has `thrift.port`, no secret
   - `curl -H "Authorization: Bearer $TOKEN" <rest>/api/v1/ping` → `pong`
   - `curl -u a:b <rest>/api/v1/ping` → 401
   - `beeline -u "jdbc:kyuubi://<host>:10009/default" -n "$USER" -p "$TOKEN" -e "SELECT 1"` → 1 row
   - same as above with a wrong `-n` → error "does not match"
   - `docker run --rm <image> ls /opt/kyuubi/jars | grep -E "hadoop-aws|aws-java-sdk"` → 2 jars
5. Work that was postponed, or points that were still in doubt during the work.

## Stop conditions (do not handle on your own)

- Step 3: `PySparkTests` fails after copying `execute_python.py`.
- Step 5: BFF/cookie related tests fail.
- Step 6: the "user does not match" or "JWKS is loaded only once" case in the suite does not pass.
- Any step that needs a Ranger change: the plan does not allow it.

## Out of scope

dbt, notebook backend (`notebook-api`), Helm chart/operator, REST removal, docs, build/deploy, Keycloak.
