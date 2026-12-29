# Deployment — hosting the backend on Render

This guide gets the FastAPI backend running publicly (HTTPS) with a Postgres
database, so the Android app works across phones anywhere — not just on the
local network.

The repo already contains everything needed:
- `backend-fastapi/Procfile` — start command for Render.
- `backend-fastapi/render.yaml` — Blueprint provisioning Postgres + the web service.
- `backend-fastapi/runtime.txt` — pins Python 3.11.9.
- Startup runs Alembic migrations automatically (`app/main.py`), so the schema is
  created on a fresh database with no manual step.
- Seeding is idempotent (`seed.py`, `seed_admin.py`) — safe on every boot.

## One-time deploy (Render dashboard)

1. **Push this branch** to GitHub (`feat/backend-deploy`, or merge it first).
2. Go to <https://dashboard.render.com> → **New → Blueprint**.
3. **Connect** this GitHub repo and select the branch. Render reads
   `backend-fastapi/render.yaml`.
4. When prompted for the `sync: false` variables, set:
   - `ADMIN_PASSWORD` — the password for the seeded `admin` account (pick a strong one).
   - *(optional)* `GROQ_API_KEY` — only if you use server-side transcription.
   `SECRET_KEY` is generated automatically; `DATABASE_URL` is wired from the DB.
5. Click **Apply**. Render provisions the paid Postgres, builds, runs migrations
   at startup, and starts the service.
6. Wait for the service to go **Live**, then verify:
   ```
   curl https://listmanager-api.onrender.com/health      # {"status":"healthy"}
   curl https://listmanager-api.onrender.com/api/stats   # aggregate counts
   ```

## Android

If the Render service is named **`listmanager-api`** (as in `render.yaml`), its
URL is `https://listmanager-api.onrender.com` — which is already the default
`BuildConfig.BASE_URL`, so **no app change is needed**. Just rebuild the APK.

If you used a different service name, set it in
`android-native/app/secrets.properties` (gitignored):
```
LISTMANAGER_BASE_URL=https://<your-service-name>.onrender.com/
```
The WebSocket URL (`wss://…/ws`) is derived automatically from this.

## Android updates (Firebase App Distribution)

Phones get new versions without a cable. The **Release: Android distribute** workflow
(`.github/workflows/android-distribute.yml`) runs when you start it by hand, or as the last step
of a tagged release (see [Releases](#releases)). It points the app at production, runs the release
unit tests, builds a release APK signed with the release key, and sends it to the `magazin`
tester group.

**versionCode** is the number of minutes since 2026-01-01 UTC. That is about 460,000 in November
2026, so every build counts as an update, whichever way it was started. The old scheme, 100 + run
number, stopped at 109.

**versionName** is the release tag for a tagged release (`2026.11.16`), and `2.0.<versionCode>`
otherwise.

The APK is not kept on GitHub, because this repository is public.

### One-time setup
1. **Release key.** Create it once, outside the repository, and keep the file and both
   passwords in a password manager. **If the key is lost, no update can be installed over the
   app already on the phones.**
   ```powershell
   & "C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe" -genkeypair -v `
     -keystore "$HOME\listmanager-release.jks" -storetype PKCS12 `
     -alias listmanager -keyalg RSA -keysize 4096 -validity 10000 `
     -dname "CN=ListManager"
   ```
   It asks for the passwords. Copy the file as base64 for GitHub:
   ```powershell
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\listmanager-release.jks")) | Set-Clipboard
   ```
2. **Firebase.** At <https://console.firebase.google.com>, create a project and add an Android
   app with package `com.darius.listmanager.v2`. Distribution needs no `google-services.json`
   and no SDK in the app. Open App Distribution, create the group `magazin`, and add the email
   of everyone who uses a shop phone. Copy the app ID (`1:...:android:...`) from Project
   settings.
3. **Service account.** In Google Cloud console, IAM, create a service account with the
   **Firebase App Distribution Admin** role, then create a JSON key for it.
4. **GitHub secrets.** In the repository, open Settings, then Secrets and variables, then
   Actions, and add:
   `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` (`listmanager`),
   `ANDROID_KEY_PASSWORD`, `FIREBASE_APP_ID`, `FIREBASE_API_KEY` (step 5), and
   `FIREBASE_SERVICE_ACCOUNT_JSON` (the whole JSON file). The workflow stops and lists any that
   are missing.
5. **In-app update prompt.** In Firebase, Project settings, download `google-services.json`. The
   app does not use the file: copy only its API key into GitHub, then delete the file.
   ```powershell
   (Get-Content -Raw "$HOME\Downloads\google-services.json" | ConvertFrom-Json).client[0].api_key[0].current_key | gh secret set FIREBASE_API_KEY --repo DariusCornescu/ListManagerApp
   ```
   In Google Cloud console, APIs & Services, enable the **Firebase App Testers API** for the
   project. If the key is restricted to a list of APIs, add that API to the list. Without it the
   check fails quietly, in the log only, and updates still come through App Tester.

For a local signed build, put the same four `LISTMANAGER_KEYSTORE_PATH`,
`LISTMANAGER_KEYSTORE_PASSWORD`, `LISTMANAGER_KEY_ALIAS` and `LISTMANAGER_KEY_PASSWORD` values in
`android-native/app/secrets.properties` (git-ignored). Without them the release build stays
unsigned.

### Publishing a version
Usually as part of a release: open Actions, then **Release: tag and notes**, then **Run workflow**.
See [Releases](#releases).

For a quick build without a tag, open **Release: Android distribute** instead, then **Run
workflow**, and type what changed.

Either way, each tester gets an email or a notification in the Firebase App Tester app.

The app also checks by itself (`util/AppUpdates.kt`), in release builds sent through Firebase only.
Every time List Manager starts, and at most once an hour when it comes back to the front, it asks
Firebase for a newer release and shows **New version available**; Android then asks to
**Install**. About has a **Caută actualizări** button for anyone who dismissed it. Android always
asks before installing an app from outside Play, so updates are never fully silent.

Once per phone:
1. The first check shows **Enable testing features**. Tap **ENABLE**, choose the Google account
   invited to `magazin` in Chrome, and wait to be sent back to the app. Pressing Back cancels it.
2. The first install asks to **Allow from this source** for List Manager.
3. A phone on a version before 2.0.108 installs once from App Tester: on those versions the
   install screen crashed (fixed by `src/release/AndroidManifest.xml`).

Each check logs under the tag `AppUpdates`: its start, each status change (for example
`NEW_RELEASE_NOT_AVAILABLE`, `DOWNLOADING`, `DOWNLOADED`), and how it ended. That is where to
look when a phone does not offer an update:
```bash
adb logcat -s AppUpdates FirebaseAppDistribution
```

### Moving a phone from the cable install, once
The app installed by cable is signed with this PC's debug key, so Android will not update it
with the release-signed one. On each phone:
1. Open the menu and make sure nothing is waiting to sync. Uninstalling deletes whatever was not
   sent: offline lists, unsent inventory, items in De rezolvat.
2. Uninstall **List Manager**.
3. Install from the Firebase email, then sign in again.

From then on, every new version arrives as an update.

## Google sign-in

People can open the app with their Google account instead of a password. It is off until the
server has a client ID. The username and password keep working either way. Removing the client ID
later locks out the people who only use Google and never set a password.

### One-time setup
In Google Cloud console, in the same project as Firebase:
1. **Google Auth Platform** (the consent screen): app name, support email, audience
   **External**, and only the basic `email`, `profile` and `openid` scopes. The publishing status
   can stay **Testing**: while only those scopes are asked for, Google lets people in who are not
   listed as test users. **In production** also needs a home page and a privacy policy address.
2. **Clients, Create client, Android**: package `com.darius.listmanager.v2` and the SHA-1 of the
   release key's certificate. Each "Release: Android distribute" run prints it. Google uses this
   client to recognize the app; its ID is not needed anywhere.
3. **Clients, Create client, Web application**: no origins or redirect addresses. Copy its client
   ID (`...apps.googleusercontent.com`). It is not a secret. The client secret is not used.
4. In the Render dashboard, `listmanager-api`, Environment, set `GOOGLE_CLIENT_ID` to that ID.

### The app
The app is built with the Web client ID in `android-native/app/build.gradle.kts`. Set
`LISTMANAGER_GOOGLE_CLIENT_ID` to build with another one; it must equal the server's
`GOOGLE_CLIENT_ID`. Google recognizes only the release build sent to phones: the preview build has
another package and key, and would need its own Android client.

### How accounts are matched
- Google's permanent account id decides which account opens, never the email.
- A Google account seen for the first time makes a new account, unless an account with that email
  exists. Then its password is asked for once, because sign-up does not check who owns an email.
  If someone else registered the address, an admin can delete that account while it is empty. An
  account with lists or a team can't be deleted, and nothing frees its email yet.
- Connecting Google from the profile asks for the password too. The link stays after a password
  change; disconnect it in the profile.
- An account made with Google has no password until the person sets one in the profile. Google can
  be disconnected only after that.

## Verify end-to-end
1. Log in on **two phones** with `admin` / your `ADMIN_PASSWORD`.
2. Add a product to the session on phone A → it appears on phone B in real time (WebSocket).
3. Toggle airplane mode on A, add offline, reconnect → the offline queue syncs.

## Plans and cost
`render.yaml` uses paid plans, on a free Hobby workspace (estimates, November 2026;
check Render's pricing page):
- Web service `0.5c-512mb`: $7/month.
- Postgres `0.1c-256mb`: about $6/month, plus 5 GB of disk at $0.30/GB. Disk can
  only grow.

Avoid the free plans for real use:
- The free web service **sleeps after ~15 min idle**; the first request after
  that takes 50s or more to wake, and live updates drop.
- The free Postgres **expires after 30 days, with a 14-day grace period before it
  is deleted** (per Render's articles in November 2026). The data is lost and the
  service then crashes at startup.

## Backups

Render keeps 3 days of point-in-time recovery on a Hobby workspace (7 on Pro), and none of it
survives the database being deleted, which already happened once. So `render.yaml` adds a cron
job, `listmanager-db-backup`, that dumps the database every day at 02:00 UTC and stores the
dump in Cloudflare R2. The job is `ops/db-backup/` (`Dockerfile` and `backup.sh`).

The job reads the server's version and dumps with the matching client. It dumps to a local file
first and checks it with `pg_restore --list`, including that
`users`, `products` and `global_sessions` have data. Only then does it upload, and it confirms
the stored size. A failed step uploads nothing and fails the run. The log never shows the
connection string or keys.

### One-time setup
1. **Cloudflare:** enable R2 and create a private bucket, for example `listmanager-backups`.
2. **R2 API token:** create one with **Object Read & Write** on that bucket only. Note the
   Account ID, Access Key ID and Secret Access Key. They are shown once.
3. **Retention:** on the bucket, add a lifecycle rule that deletes objects after 90 days.
   Optional: a bucket lock rule, so a leaked key cannot delete recent backups.
4. **Render:** after the Blueprint syncs, open `listmanager-db-backup` → Environment and set
   `R2_ACCOUNT_ID`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` and `R2_BUCKET`. Until then
   each run fails with `missing settings: ...`, and nothing else happens.
5. **First run:** click **Trigger Run**. The log should end with
   `backup ok: listmanager/YYYY/MM/DD/listmanager-<time>-pgNN.dump (<size> bytes, PostgreSQL NN)`,
   and the file
   should be in the bucket. In Render's account settings, turn on notifications for failed jobs.

Anyone with the R2 key can read the whole database, users and password hashes included. Keep
the bucket private and the token limited to it.

### Restore
Never restore over production. Restore into a new, empty database, check it, then point the app
at it, or copy back only what is missing.

The dump is in PostgreSQL's custom format. The job dumps with the client that matches the
server, and the file name ends in the version, for example `-pg16.dump`. Restore with the same
`pg_restore` version into a server of that version: a newer client's output can fail on an older
server. The backup image has clients 16 to 18 in `/usr/libexec/postgresqlNN`:

```bash
docker build -t listmanager-db-backup ops/db-backup
docker run --rm -it --entrypoint sh \
  -e AWS_ACCESS_KEY_ID=<key id> -e AWS_SECRET_ACCESS_KEY=<secret> -e AWS_DEFAULT_REGION=auto \
  -e TARGET_URL='postgresql://<user>:<password>@<host>:5432/<new empty database>' \
  listmanager-db-backup -c '
    aws s3 cp s3://<bucket>/listmanager/YYYY/MM/DD/<file>-pgNN.dump /tmp/restore.dump \
      --endpoint-url https://<account id>.r2.cloudflarestorage.com &&
    /usr/libexec/postgresqlNN/pg_restore --no-owner --no-privileges --exit-on-error \
      -d "$TARGET_URL" /tmp/restore.dump'
```

Then compare row counts for `users`, `products`, `distributors` and `global_sessions` with what
you expect. The restored `alembic_version` holds the schema revision. The app's startup
migrations take it from there.

### Monthly restore test
Once a month, restore the latest backup into a local Postgres of the same version as the file
name (`docker run -d -p 5433:5432 -e POSTGRES_PASSWORD=<pw> postgres:NN-alpine`) with the
command above, and check the row counts. A backup that has never been restored is not proven.

### Cost
A Render cron job is billed per minute it runs, with a small monthly minimum (about $1). R2 is
free up to 10 GB stored, and the dump is a few MB. Check both pricing pages.

## CI/CD

```
pull request ──> CI (only the changed parts) ──> ci-ok ──> merge (you, or the auto-merge label)
development  ──> CI (everything) ──> all checks pass ──> Render deploys ──> smoke test ──> rollback?
tag v*       ──> Release: tag and notes ──> GitHub Release ──> Android to the phones
```

The design follows the KlusAI webos pipeline, cut down to this project. The workflows, their
naming and the extra gates are described in [`.github/workflows/README.md`](.github/workflows/README.md).

**CI** (`.github/workflows/ci.yml`) runs on every pull request and on every push to
`development`:
- `changes` decides which jobs a pull request needs:
  - `backend-fastapi/**` runs `backend`: pip-audit, then pytest on SQLite and a real
    PostgreSQL 17.
  - `android-native/**` runs:
    - `android`: unit, Robolectric and Compose tests, lint, the preview APK and its 16 KB checks;
    - `android-instrumented`: the instrumented tests on an API 34 emulator.
  - `backend-fastapi/**` or `android-native/**` runs `e2e-contract`: the Android client against
    a live backend.
  - `.github/**` runs `actionlint` (which also runs shellcheck) and `ci-scripts` (the tests of
    `.github/scripts`).

  A change to `ci.yml` runs all of them, and a push to `development` always runs all of them.
- `hygiene` runs every time:
  - it rejects committed keystores, credentials files and token-shaped strings;
  - on a pull request, it also rejects AI attribution in the commits or the description.
- **A green job is not enough.** After each test run, `check_test_report.py` reads the results.
  - It fails the job if no test ran, if a test failed, or if a test skipped without an entry in
    [`.github/test-skips.txt`](.github/test-skips.txt).
  - Each entry there says why the skip is acceptable.
  - The counts appear in the run summary.
- `ci-ok` passes when every other job passed or was skipped. It is the only check branch
  protection needs, so a docs-only pull request can still merge.
- `development-red`:
  - **When CI fails on `development`:** it opens one issue labelled `development-red`.
  - **When CI is green again:** it closes that issue.
  - It never blocks a merge.
- **Caching and updates.** pip and Gradle are cached. Actions are pinned to
  commit SHAs. Dependabot (`.github/dependabot.yml`) opens one grouped pull request a week when
  they have updates.

**Deploy.** `render.yaml` sets `autoDeployTrigger: checksPass`, so Render deploys a
`development` commit only after every GitHub check on it has passed (skipped counts as passed).
A commit with a failed check is not deployed. Fix forward with a new commit, or start
**Manual Deploy** in the Render dashboard.

**Post-deploy: smoke test and rollback** (`.github/workflows/deploy-smoke.yml`). Render posts
each deploy to GitHub as a deployment in the environment `development - listmanager-api`. When
it reaches its final state, the workflow checks the commit that just went live:
- it fails if Render reports the deploy as failed. Production then still runs the previous
  version.
- it fails if `/health` is not `healthy` within 3 minutes.
- it fails if `/api/stats` cannot read the database.

### Rollback
When those checks fail on a deploy that Render reported as successful, the workflow handles it
itself:
- **Normally:** it rolls production back to the previous deploy, using the Render API, and waits
  for `/health` again.
- **When the release changed the database schema:** any file under
  `backend-fastapi/alembic/versions/` counts. It does **not** roll back. The database has already
  been migrated, and the older code may not work with it. Fix forward instead.
- **When a `production-incident` issue is already open:** it does not roll back again either. A
  second rollback in a row needs a person.

Either way it opens, or comments on, one issue labelled `production-incident`. The issue says
what it did. A rollback through the API keeps automatic deploys on, unlike a rollback in the
dashboard, so the next green commit on `development` deploys as usual. Close the issue once that
has happened.

**One-time setup.** Without these two values the workflow does not roll back. It warns and still
opens the issue.
1. In the Render dashboard, open Account settings, then API Keys, and create a key. Then:
   ```bash
   gh secret set RENDER_API_KEY --repo DariusCornescu/ListManagerApp
   ```
   It prompts for the value. Never put the key in a command line, a log or an issue.
2. The service ID is the `srv-…` part of the `listmanager-api` dashboard URL. It is not secret:
   ```bash
   gh variable set RENDER_SERVICE_ID --repo DariusCornescu/ListManagerApp --body srv-xxxxxxxx
   ```

### Releases
The backend deploys on its own, after every green commit. A release marks a point in that history,
writes it down, and ships the Android app.

There are two ways to start one:
- **From the head of `development`.** Open Actions, then **Release: tag and notes**, then **Run
  workflow**.
- **For a specific commit.** Push a tag for it:
  ```bash
  git tag v2026.11.16 <sha>
  git push origin v2026.11.16
  ```

The workflow then:
1. Checks that the commit is on `development` and that its `ci-ok` is green.
2. Tags it `vYYYY.MM.DD`, or `vYYYY.MM.DD.2` (`.3` and so on) if that day already has one.
3. Creates a GitHub Release. Its notes list the pull requests merged since the previous tag,
   grouped by the prefix of their title (`feat:`, `fix:`, `sec:`, …). Clear, conventional titles
   therefore matter.
4. Sends the Android build to the phones, named after the tag, with the pull request titles as
   the tester notes.

### Pull requests: labels and auto-merge
Two labels decide whether a pull request merges by itself (`.github/workflows/auto-merge.yml`):
- **`auto-merge`**: merges into `development` as soon as `ci-ok` passes on its latest commit.
  The merge is a normal merge commit, made by `github-actions[bot]`.
- **`needs-review`**: waits for you. It always wins, even next to `auto-merge`.

The workflow also skips a pull request that is a draft, comes from a fork, targets another
branch, or has conflicts. Each run says in its log why it did or did not merge. To stop a
merge, remove `auto-merge` or add `needs-review`; it never merges a commit CI did not check.

A merge made with `GITHUB_TOKEN` starts no workflows, so CI would not run on the new
`development` commit and Render would not deploy it. The workflow therefore starts CI on
`development` itself (`ci.yml` accepts `workflow_dispatch`). When two merges land close together,
that run may check the later commit; Render then deploys that one, which holds both.

Claude sessions label the pull requests they open:
- **`auto-merge`**: documentation, a merge that only resolves conflicts, CI or workflow fixes
  that don't touch production, and Dependabot updates with green tests.
- **`needs-review`**: anything else, including UI, behavior changes, schema or migrations,
  auth and security, production data, `render.yaml` and deploys, Android signing or
  distribution, and new dependencies. When unsure, `needs-review`.

You can change any label at any time.

### Branch protection (one-time, by you)
Protect `development` once this is merged, and after `ci-ok` has run at least once.
The settings below do three things:
- every change needs a pull request, with no approval required, since you work alone;
- `ci-ok` must be green before a merge;
- force pushes and branch deletion are blocked.

`enforce_admins: true` applies all of this to you as well. Set it to `false` if you want an
emergency bypass.

```bash
gh api -X PUT repos/DariusCornescu/ListManagerApp/branches/development/protection --input - <<'EOF'
{
  "required_status_checks": { "strict": false, "checks": [{ "context": "ci-ok" }] },
  "enforce_admins": true,
  "required_pull_request_reviews": { "required_approving_review_count": 0 },
  "restrictions": null,
  "allow_force_pushes": false,
  "allow_deletions": false
}
EOF
```

Check it: `gh api repos/DariusCornescu/ListManagerApp/branches/development/protection`.

## Local development
Runs on SQLite by default (`sqlite:///./listmanager.db`) — copy
`backend-fastapi/.env.example` to `.env`, set `SECRET_KEY` and `ADMIN_PASSWORD`,
then `uvicorn app.main:app --reload` from `backend-fastapi/`.
