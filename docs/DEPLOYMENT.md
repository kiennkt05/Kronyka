# Deployment & Build Guide

🌐 **Language**: [English (Current)](DEPLOYMENT.md) | [🇻🇳 Tiếng Việt](DEPLOYMENT.vi.md)

This document explains how to build, run, and configure **Kronyka** using Docker/Podman or directly on your machine.

---

## 1. How the Docker Build Works

The project uses a two-stage `Containerfile` based on **Eclipse Temurin 25** and **Spring Boot 4.1**.

### 1.1. Build Stages

```mermaid
flowchart LR
    subgraph Stage1["Stage 1: Build & Extract"]
        A["Source Code & Gradle"] --> B["./gradlew bootJar -x test"]
        B --> C["Extract JAR layers<br/>(jarmode=tools)"]
    end

    subgraph Stage2["Stage 2: Runtime Image"]
        C --> D["Copy layers into JRE 25"]
        D --> E["Generate AOT Cache<br/>(java -XX:AOTCacheOutput=app.aot ...)"]
        E --> F["Run as non-root user (kronyka)"]
    end
```

1. **Stage 1 (Builder)**:
   - Uses `eclipse-temurin:25-jdk-alpine`.
   - Copies Gradle wrapper and dependencies first (so Docker caches them if code didn't change).
   - Builds the runnable JAR and extracts it into separate layers (`dependencies`, `spring-boot-loader`, `application`).

2. **Stage 2 (Runner)**:
   - Uses lightweight `eclipse-temurin:25-jre-alpine`.
   - Runs as an unprivileged user `kronyka` for security.
   - **Java 25 AOT Cache**: Runs a quick training step during the image build:
     ```dockerfile
     RUN JWT_SECRET="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')" java -XX:AOTCacheOutput=app.aot \
         -Dspring.context.exit=onRefresh \
         -Dspring.datasource.url=jdbc:h2:mem:aotdb \
         -Dspring.datasource.driver-class-name=org.h2.Driver \
         -jar application.jar
     ```
     This pre-caches class metadata and Spring context reflection, so the JVM doesn't have to load and verify all classes from scratch when the container boots.

---

## 2. Running with Docker Compose (`compose.yaml`)

The setup includes 2 services:
- **`postgres`**: PostgreSQL 18 Alpine database with data stored in a Docker volume (`pgdata`).
- **`app`**: The Spring Boot backend running on port `8080`. It waits until PostgreSQL is healthy before starting.

### Signing keys

Generate 32 random bytes once per environment with `openssl rand -hex 32` or
`python -c "import secrets; print(secrets.token_hex(32))"`. Supply the hex string as
`JWT_SECRET` through the deployment secret store to every replica. Preserve the exact
text between restarts. Rotation invalidates old tokens. The app rejects missing or malformed keys.
Format checks cannot prove randomness. Never copy a test key, commit a populated .env file,
print the resolved Compose environment, or supply deployment credentials during image build.
Training generates a disposable secret. The dev profile and test resources generate ephemeral keys.

After building the JAR, verify training, mandatory cache loading, startup failure
without a signing key and local development startup in a disposable container.

```powershell
$jar = (Get-Item build/libs/*.jar).FullName
docker run --rm --network none -v "${jar}:/app.jar:ro" -v "${PWD}/src/test/aot/verify.sh:/verify.sh:ro" eclipse-temurin:25-jre sh /verify.sh
```

For the optional Redis admission controller, add `-f compose.admission.yaml` after
`-f compose.yaml`. See [ADR-006](phase2/adr/ADR-006-overload-protection.md) for quotas and proxy trust.

### Common Commands:
```bash
# Build and start everything in the background
docker compose up --build -d

# View live application logs
docker compose logs -f app

# Check status of containers
docker compose ps

# Stop containers (keeps database data)
docker compose down

# Stop containers and reset database completely
docker compose down -v
```

---

## 3. Environment Variables

These variables are defined in `.env.example` and can be customized in `compose.yaml`:

| Variable | Default Value | Description |
|---|---|---|
| `SERVER_PORT` | `8080` | Port the app listens on |
| `POSTGRES_DB` | `kronyka` | Database name |
| `POSTGRES_USER` | `kronyka` | Database username |
| `POSTGRES_PASSWORD` | `kronyka_secret` | Database password |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://postgres:5432/kronyka` | Database JDBC URL |
| `JWT_SECRET` | Required | At least 64 randomly generated hex characters |
| `JWT_EXPIRATION` | `86400` | Token expiration time in seconds (default: 24 hours) |
| `KRONYKA_AUCTION_SETTLEMENT_ENABLED` | `true` | Turn the background settlement worker on or off |
| `KRONYKA_AUCTION_SETTLEMENT_FIXED_DELAY_MS` | `5000` | How often the worker checks for ended auctions (ms) |
| `KRONYKA_AUCTION_SETTLEMENT_BATCH_SIZE` | `50` | Maximum number of auctions settled per scan |

---

## 4. Local Development (Without Docker for App)

If you prefer developing directly on your machine:
```bash
# 1. Start only the PostgreSQL database
docker compose up -d postgres

# 2. Run the application (requires JDK 25 installed)
./gradlew bootRun --args='--spring.profiles.active=dev'

# 3. Run all tests
./gradlew test
```

## 5. V3 with two replicas

Follow the [V3 handoff](phase2/03-scalability/HANDOFF.md) for commands, isolated
tests, migration checks and rollback. Apply `compose.v3.yaml` **after** `compose.yaml`
and `compose.scale.yaml`. The V3 gateway replaces incoming forwarding headers
with the immediate client address. Only GET and HEAD may fail over to the other
instance. All application 503 responses are returned directly. A disconnected
write may have committed. Check auction state before replaying it.
Both processes share the signing key and the same namespace in each private Redis
service. Keep the subnet isolated. The sample deployment has no TLS termination.
Expose only Nginx to a trusted network or put a TLS endpoint in front of it and
review the trusted proxy chain before making it public. Do not publish either
Redis port, the PostgreSQL port, the JVM ports or management endpoints.

Both V3 Redis services use `unless-stopped`. Process termination triggers a
restart with empty volatile state. Quotas refill immediately after a restart.
An explicit stop requires an operator start. Check an API response after
recovery because gateway health alone does not check Redis.

Review [cache settings and fault handling](phase2/adr/ADR-005-cache-aside.md)
and [quota settings and response codes](phase2/adr/ADR-006-overload-protection.md).
The single-node Redis overlays have independent service names and settings.
Use the V3 overlay alone on top of the two-node configuration.

### Four-CPU benchmark profile

The [Phase 6 profile](phase2/03-scalability/kaggle-phase6-2026-12-18/RESULTS.md)
uses two JVMs, five database connections and two BCrypt permits per JVM.
Supply the same deployment secrets to both replicas through the environment.
Check for exported V3 overrides before using the file. Shell variables take
precedence. Pass the same options to every Compose invocation.

```sh
docker compose --env-file deploy/v3/phase5.env -p kronyka-v3 \
  -f compose.yaml -f compose.scale.yaml -f compose.v3.yaml config --quiet
```

For an isolated deployment replace `config --quiet` with `up -d --build --wait`.
Verify migrations, both JVMs, gateway reads and each Redis independently as
described in the [handoff](phase2/03-scalability/HANDOFF.md). Compose retains
its CPU caps and 100 ms admission timeout. The native Kaggle runner shares a
four-CPU cgroup and uses 400 ms. Applying the file changes quotas and permits
only. Keep the base settings for unmeasured hosts. To roll back, drain requests
and recreate both JVMs together without the file or corresponding shell overrides.
Leave PostgreSQL volumes intact. Rotate the cache namespace after a data restore.
