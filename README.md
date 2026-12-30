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

