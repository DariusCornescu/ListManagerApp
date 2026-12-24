# ListManager

A voice-driven, offline-first restocking app: you say in Romanian what is missing, the Android
app matches each phrase to a catalog product on the phone, and the finished list becomes one
order PDF per distributor.

The repository holds a native Android app in Kotlin (the complete client), a FastAPI backend
that syncs lists between phones, and a smaller Flutter client on the same API.

<table>
  <tr>
    <td align="center" width="25%"><img src="docs/screenshots/voice.jpg" alt="Voice capture with a suggestion" width="200"><br><sub><b>Voice capture</b><br>a close match is offered, not guessed</sub></td>
    <td align="center" width="25%"><img src="docs/screenshots/session.jpg" alt="Current session with quantities" width="200"><br><sub><b>Session</b><br>items, quantities, distributor</sub></td>
    <td align="center" width="25%"><img src="docs/screenshots/catalog.jpg" alt="Product catalog grouped by distributor" width="200"><br><sub><b>Catalog</b><br>by distributor, with aliases</sub></td>
    <td align="center" width="25%"><img src="docs/screenshots/pdfs.jpg" alt="Generated order PDFs" width="200"><br><sub><b>Orders</b><br>one PDF per distributor</sub></td>
  </tr>
</table>

Phone screenshots from the October 2025 build. The app was redesigned in 2026 and its interface
is now in Romanian; the row below shows the current screens, rendered by the app's Robolectric
UI tests with test data (more in [docs/images/](docs/images/)).

<table>
  <tr>
    <td align="center" width="25%"><img src="docs/images/home-listening.png" alt="Home screen while listening" width="200"><br><sub><b>Dictating</b></sub></td>
    <td align="center" width="25%"><img src="docs/images/journey-home-suggestion.png" alt="Did you mean sheet" width="200"><br><sub><b>"Did you mean?"</b></sub></td>
    <td align="center" width="25%"><img src="docs/images/list-light.png" alt="Current list grouped by distributor" width="200"><br><sub><b>List by distributor</b></sub></td>
    <td align="center" width="25%"><img src="docs/images/sync-decisions.png" alt="Sync decisions screen" width="200"><br><sub><b>Sync conflicts to decide</b></sub></td>
  </tr>
</table>

## What it does

- **Voice capture.** Tap the microphone and speak. Android's speech recognizer runs in `ro-RO`,
  and the phrase is split into products and quantities.
- **On-device matching.** A fuzzy ranker scores the phrase against product names and aliases on
  the phone. A clear match is added to the list, a close one opens a "did you mean" sheet, and
  a phrase that matches nothing is kept as an unknown product to add to the catalog later.
- **Sessions.** The list being built is a session with per-item quantities. It belongs to one
  user or to a team, and team members see each other's changes live over a WebSocket.
- **Catalog by distributor.** Products are grouped by distributor and carry aliases: other
  names or pronunciations the ranker also matches against. Admins edit the catalog and can
  import it in bulk.
- **One PDF per distributor.** The session's items are grouped by distributor and written to
  one PDF each, to open or share from the phone.
- **Offline-first sync.** The catalog and the list live in a local Room database. Changes made
  offline wait in an outbox and are sent by WorkManager when the network returns. Writes carry
  a version; when two people changed the same item, the server answers 409 and the app asks
  which version to keep.
- **Inventory count.** A separate screen takes dictated rows of product, quantity and price,
  totals them and exports a PDF.

## How it works

```mermaid
flowchart LR
    mic["Microphone<br/>Android speech recognizer (ro-RO)"] --> rank["On-device ranker<br/>ProductRanker + embeddings"]
    rank --> room[("Room<br/>catalog, session, outbox")]
    room --> pdf["One PDF<br/>per distributor"]
    room -- "REST + item version<br/>(409 on conflict)" --> api["FastAPI"]
    api --> db[("PostgreSQL<br/>SQLite in dev")]
    api -- "WebSocket /ws" --> phones["Other phones"]
```

Android paths are relative to `android-native/app/src/main/java/com/darius/listmanager/`,
backend paths to `backend-fastapi/app/`.

1. **Speech to text.** `data/speech/AndroidSpeechProvider.kt` wraps Android's
   `SpeechRecognizer` with the language set to `ro-RO`.
2. **Text to product.** `data/usecase/ResolveSpokenProductUseCase.kt` splits the phrase
   (`util/PhraseSegmenter.kt`), reads spoken quantities (`util/SpokenQuantity.kt`) and ranks
   the catalog with `util/ProductRanker.kt`. The ranker combines Levenshtein, Jaccard,
   phonetic, prefix and number-aware scores from `util/SimilarityEngine.kt` over text
   normalized by `util/TextNorm.kt`. A bundled multilingual sentence-embedding model
   (`data/embedding/EmbeddingModel.kt`, ONNX Runtime) adds semantic candidates; without the
   model files, matching uses the fuzzy scores alone.
3. **Decision.** A top score of 0.82 or more with no close runner-up is added directly. From
   0.60, or for a clear leader from 0.50, up to five suggestions are shown. Anything lower is
   stored as an unknown product.
4. **Local write and sync.** The item is written to Room (`data/local/`) and queued as a
   pending operation. `sync/SyncWorker.kt` and `sync/SyncService.kt` send the queue to the API
   (`routers/sessions.py`), which records each change in an operation log (`sync_ops.py`) and
   broadcasts it to the other members (`websocket_manager.py`).
5. **PDFs.** `data/usecase/GeneratePdfsUseCase.kt` groups the session's items by distributor
   and `data/repository/PdfRepository.kt` draws one PDF per group with Android's
   `PdfDocument`.

All matching happens on the phone; the server never ranks products.

## Tech stack

| Part | Technology |
| --- | --- |
| Android app | Kotlin 2.1, Jetpack Compose with Material 3, Room, WorkManager, Retrofit and OkHttp, ONNX Runtime; min SDK 34 |
| Backend | Python 3.11, FastAPI, SQLAlchemy 2, Alembic, Pydantic 2; PostgreSQL in production, SQLite in development |
| Auth and real-time | JWT (PyJWT) with rotating refresh tokens, bcrypt, slowapi rate limiting, WebSocket |
| Flutter client | Dart SDK ^3.9.2, `http`, `web_socket_channel`, `flutter_secure_storage` |
| Hosting and delivery | Render (API, PostgreSQL, daily backup job to Cloudflare R2), Firebase App Distribution for Android builds, GitHub Actions |

## Repository layout

```
android-native/    Android app: Compose UI, Room, voice matching (util/), sync (sync/)
backend-fastapi/   FastAPI app (app/), Alembic migrations (alembic/), tests (tests/), render.yaml
flutter_ui/        Flutter client: sign-in, catalog, shared list, live updates
ops/db-backup/     Docker job that dumps PostgreSQL to Cloudflare R2
docs/              Design notes, audits, progress log; images and screenshots for this README
pictures/          The original October 2025 phone screenshots
.github/workflows/ CI, post-deploy smoke test, Android distribution, auto-merge
```

## Running it

Commands are for PowerShell on Windows.

### Backend

```powershell
cd backend-fastapi
python -m venv venv
.\venv\Scripts\Activate.ps1
pip install -r requirements.txt
Copy-Item .env.example .env   # then set SECRET_KEY
uvicorn app.main:app --reload
```

On startup the app runs the Alembic migrations and seeds the catalog. Environment variables,
all described in [backend-fastapi/.env.example](backend-fastapi/.env.example):

| Variable | Purpose |
| --- | --- |
| `SECRET_KEY` | JWT signing secret. Required; the app does not start without it. |
| `DATABASE_URL` | Database connection. Defaults to a local SQLite file. |
| `ADMIN_PASSWORD` | Seeds the admin account. Without it no admin user is created. |
| `CORS_ORIGINS` | Browser origins allowed, for the Flutter web build. |
| `ALGORITHM`, `ACCESS_TOKEN_EXPIRE_MINUTES`, `REFRESH_TOKEN_EXPIRE_DAYS`, `REFRESH_REUSE_GRACE_SECONDS` | Token settings, with defaults. |
| `RATE_LIMIT_ENABLED` | Rate limiting on the auth endpoints, on by default. |
| `SEED_DEV_USERS`, `TEST_USER_PASSWORD` | Optional test user for development. |
| `GROQ_API_KEY`, `TRANSCRIPTION_MODEL`, `MAX_AUDIO_BYTES` | Optional, for the transcription endpoint. |

### Android

Needs JDK 17 and the Android SDK.

```powershell
cd android-native
Copy-Item app\src\main\java\com\darius\listmanager\network\ApiConfig.kt.example `
          app\src\main\java\com\darius\listmanager\network\ApiConfig.kt
.\gradlew assembleDebug
```

`ApiConfig.kt` is git-ignored and the project does not compile without it; edit it to point at
your backend (`http://10.0.2.2:8000/` from the emulator). Details are in
[android-native/README.md](android-native/README.md). The embedding model files are not in
git; fetch them as described in
[app/src/main/assets/README.md](android-native/app/src/main/assets/README.md), or the app runs
with fuzzy matching only.

### Flutter

```powershell
cd flutter_ui
flutter pub get
flutter run --dart-define=API_BASE_URL=http://10.0.2.2:8000
```

## Tests

| Part | Command | What runs |
| --- | --- | --- |
| Backend | `cd backend-fastapi; pytest -q` | API, auth, sync idempotency and convergence, migrations, WebSocket scoping |
| Android, JVM | `cd android-native; .\gradlew testDebugUnitTest` | Unit tests, Robolectric Compose UI tests, the voice matching benchmark |
| Android, device or emulator | `cd android-native; .\gradlew connectedPreviewAndroidTest` | Instrumented tests |
| Flutter | `cd flutter_ui; flutter analyze; flutter test` | Analyzer, unit and widget tests |

GitHub Actions runs all of these on pull requests ([.github/workflows/ci.yml](.github/workflows/ci.yml)),
plus a job that runs the Android client against a live backend on PostgreSQL.

## Status and known limits

- In use on a real phone; Android builds reach testers through Firebase App Distribution, and
  the backend deploys to Render from the `development` branch.
- Android only for the full feature set. The Flutter client has no voice input, no offline
  queue, no PDF generation and no team switching
  ([flutter_ui/README.md](flutter_ui/README.md)).
- The Android app needs Android 8.0 or newer (min SDK 26).
- Speech recognition is the phone's own recognizer, set to Romanian. The backend has a
  transcription endpoint (`/api/speech/transcribe`), but the Android app does not call it yet.
- The voice benchmark corpus is a handful of cases, too small to state an accuracy figure
  ([docs/VOICE-BENCHMARK.md](docs/VOICE-BENCHMARK.md)).
- The phone screenshots at the top predate the 2026 redesign.
- No license file yet, so no reuse rights are granted.

## Further reading

- [DEPLOYMENT.md](DEPLOYMENT.md): hosting on Render, Android release signing and updates,
  backups and restore, CI/CD.
- [docs/SYNC_DESIGN.md](docs/SYNC_DESIGN.md): offline sync and conflict handling.
- [docs/SPEECH_DESIGN.md](docs/SPEECH_DESIGN.md): voice input and the ranking algorithm.
- [docs/PROGRESS.md](docs/PROGRESS.md): running log of changes and open questions.

Older background, written before the 2026 redesign and not kept in step with the code:
[APP_DESCRIPTION.md](APP_DESCRIPTION.md), [How_it_works.md](How_it_works.md),
[Server-side.md](Server-side.md) (in Romanian),
[README-Project_Ideea.md](README-Project_Ideea.md).
