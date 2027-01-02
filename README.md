# Vault — Cloud Drive App

[![CI](https://github.com/hamzalekhbioui/Cloud_Drive_App/actions/workflows/ci.yml/badge.svg)](https://github.com/hamzalekhbioui/Cloud_Drive_App/actions/workflows/ci.yml)

A full-stack personal cloud storage application. Upload, organise, preview, and manage your files from any browser, backed by **Azure Blob Storage** and a **Spring Boot** REST API.

## Run the API and PostgreSQL locally

1. With Docker Compose installed, copy `.env.example` to `.env` in the project root if you don't already have one.
2. Set `JWT_SECRET` and `ADMIN_JWT_SECRET` to different random values of at least 32 characters each. For example, run `openssl rand -hex 32` separately for each value. Keep `.env` private.
3. To enable uploads, set `AZURE_STORAGE_CONNECTION_STRING` and check `AZURE_STORAGE_CONTAINER_NAME`. You can leave Azure unconfigured for a startup check.
4. Run `docker compose config --quiet`, then `docker compose up --build -d`.

Once the API starts, open [the health endpoint](http://localhost:8081/health) and check for `UP`. Compose maps host port 8081 to container port 8080. PostgreSQL uses host port 5432. The Vite frontend runs separately.

Use `docker compose logs backend` to diagnose startup issues and `docker compose down` to stop the services while retaining the database volume.

## Subscription limits

The user-facing subscription API reports the effective plan and the stored lifecycle status. The admin API keeps the assigned plan visible after cancellation.

| Status | Effective limits |
| --- | --- |
| `ACTIVE`, `TRIALING` | Assigned plan until the earlier of the subscription end and the current period end. With neither date, access continues unless cancellation is scheduled. |
| `CANCELLED` | Assigned plan only while a recorded term remains. Admin cancellation ends access to paid limits immediately. |
| `PAST_DUE` | FREE immediately by default. Set `SUBSCRIPTION_PAST_DUE_GRACE_DAYS` to a positive number of days to allow grace after the current period ends. Grace requires a period end and cannot extend past an explicit subscription end. |
| `PAUSED`, `UNPAID`, `INCOMPLETE`, `INCOMPLETE_EXPIRED`, or no subscription | FREE |

Downgrades preserve existing files, storage usage, teams and members. New uploads must fit both the file and storage limits. Team creation and membership use the owner's limits. Pending invites count toward new invitations, and acceptance requires an available active seat.

Rate limits refresh at the term deadline or within five minutes. Admin changes invalidate the affected user's bucket on the API instance handling the change as soon as the transaction commits.

## Folder hierarchy and upgrades

Use the folder API to change parents. It checks every ancestor and serializes changes within each personal or team tree. A null parent places the folder at the root. PostgreSQL rejects deletion while any subfolder or file, including a trashed file, still references the folder. Move those items first.

Flyway V20 checks existing links while writes to `folders` and `files` are blocked. Allow time for this check when upgrading a large database. A missing parent, missing folder, ownership or team mismatch, or cycle stops the migration without changing user data.

If V20 stops, inspect the reported row and follow its parent links. For a cycle, the reported folder may be below the loop. Confirm the intended destination with the owner, correct the affected reference in the same scope, then retry startup. A null `parent_id` or `folder_id` means the root of that scope.

## Regression tests and coverage

Run the backend from the repository root with Docker available. Testcontainers starts isolated PostgreSQL and Azurite instances. The coverage profile runs the suite once and writes JaCoCo HTML, XML and CSV reports under `target/site/jacoco/`.

```powershell
.\mvnw.cmd -Pcoverage clean verify
```

On Linux or macOS use `./mvnw -Pcoverage clean verify`. For a test run without coverage, use the Maven `test` goal without the profile.

Run the frontend suite from `frontend/`. Vitest includes application TypeScript and TSX files even when no test imports them. It excludes tests, setup files and type declarations.

```sh
npm ci
npm run test:coverage
```

Open `target/site/jacoco/index.html` or `frontend/coverage/index.html` to inspect individual files. The frontend also writes `frontend/coverage/coverage-summary.json`. The CI workflow saves the reports as `backend-coverage` and `frontend-coverage` artifacts.

### AUD-10 baseline

These are local measurements with JDK 25 targeting Java 17 and Node.js 24. CI uses Java 17 and Node.js 22, so results can vary slightly. No numerical threshold is enforced.

| Suite | Passing tests | Lines | Branches |
| --- | ---: | ---: | ---: |
| Backend · JaCoCo | 147 | 71.82% (2,008/2,796) | 50.20% (372/741) |
| Frontend · Vitest V8 | 29 | 25.24% (358/1,418) | 22.39% (243/1,085) |

The backend count includes 30 end-to-end cases and one migration test. The tests cover file permissions, share revocation, folder cycles, subscription enforcement, failed uploads, quota compensation and competing cleanup transactions. Frontend tests exercise individual share revocation, upload recovery and partial batch deletion, including retries and pagination.

